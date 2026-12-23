"""重排（M5-09）。

真实模式调用通义 qwen3-rerank；500ms 超时或失败时保留 RRF 顺序，绝不阻塞回答。
Mock 模式用词面覆盖率打分，便于离线回归验证“重排确实改变了顺序”。
"""

from __future__ import annotations

import asyncio
import hashlib
import time
from typing import Any, Protocol

import httpx

from ..config import Settings
from .sparse import tokenize

_RERANK_PATH = "/api/v1/services/rerank/text-rerank/text-rerank"


class RerankProvider(Protocol):
    # 分数低于它视为“没有依据”。每个模型的打分尺度不同，换模型必须用 eval_rag.py 重新标定
    min_relevance: float

    async def rerank(self, query: str, documents: list[str], top_k: int) -> list[tuple[int, float]]: ...

    def stats(self) -> dict[str, Any]: ...

    async def aclose(self) -> None: ...


class MockReranker:
    min_relevance = 0.05

    def __init__(self, timeout_ms: int = 500) -> None:
        self._timeout = timeout_ms / 1000

    async def rerank(self, query: str, documents: list[str], top_k: int) -> list[tuple[int, float]]:
        started = time.perf_counter()
        if self._timeout <= 0:
            raise TimeoutError("rerank timeout")
        query_terms = set(tokenize(query))
        scored: list[tuple[int, float]] = []
        for index, document in enumerate(documents):
            terms = set(tokenize(document))
            overlap = len(query_terms & terms) / len(query_terms) if query_terms else 0.0
            # 极小抖动只用于同分排序，不改变“是否相关”的判断
            jitter = int(hashlib.blake2b(document.encode("utf-8"), digest_size=2).hexdigest(), 16) / 65535
            scored.append((index, round(overlap + 0.001 * jitter, 6)))
        scored.sort(key=lambda item: (-item[1], item[0]))
        _ = time.perf_counter() - started
        return scored[:top_k]

    def stats(self) -> dict[str, Any]:
        return {"mode": "mock", "model": "mock-overlap"}

    async def aclose(self) -> None:
        return None


class DashScopeReranker:
    # 2026-12-22 用 qwen3-rerank 标定：越界题最高 0.45，有答案的题最低 0.68
    min_relevance = 0.5

    def __init__(self, settings: Settings) -> None:
        self._api_key = settings.dashscope_api_key
        self._model = settings.rerank_model
        self._url = settings.dashscope_base_url.rstrip("/") + _RERANK_PATH
        self._timeout = settings.rerank_timeout_ms / 1000
        self._client = httpx.AsyncClient(timeout=max(self._timeout, 0.05), trust_env=False)
        self._stats: dict[str, Any] = {"calls": 0, "failures": 0, "timeouts": 0, "lastError": ""}

    async def rerank(self, query: str, documents: list[str], top_k: int) -> list[tuple[int, float]]:
        payload = {
            "model": self._model,
            "input": {"query": query, "documents": documents},
            "parameters": {"return_documents": False, "top_n": top_k},
        }
        headers = {"Authorization": f"Bearer {self._api_key}", "Content-Type": "application/json"}
        try:
            response = await asyncio.wait_for(
                self._client.post(self._url, json=payload, headers=headers),
                timeout=self._timeout,
            )
            self._stats["calls"] += 1
            if response.status_code != 200:
                raise RuntimeError(f"HTTP {response.status_code}: {response.text[:200]}")
            results = (response.json().get("output") or {}).get("results") or []
            if not results:
                raise RuntimeError("响应中没有 results")
            ranked = [
                (int(item.get("index", 0)), float(item.get("relevance_score", 0.0)))
                for item in results
            ]
            ranked.sort(key=lambda item: -item[1])
            return ranked[:top_k]
        except TimeoutError as exc:
            self._stats["timeouts"] += 1
            raise TimeoutError("rerank timeout") from exc
        except Exception as exc:  # noqa: BLE001
            self._stats["failures"] += 1
            self._stats["lastError"] = str(exc)[:200]
            raise RuntimeError(f"rerank failed: {exc}") from exc

    def stats(self) -> dict[str, Any]:
        return {"mode": "real", "model": self._model, **self._stats}

    async def aclose(self) -> None:
        await self._client.aclose()


def create_reranker(settings: Settings) -> RerankProvider:
    mode = settings.rerank_mode
    if mode == "auto":
        mode = "real" if settings.dashscope_api_key.strip() else "mock"
    if mode == "real" and settings.dashscope_api_key.strip():
        return DashScopeReranker(settings)
    return MockReranker(settings.rerank_timeout_ms)
