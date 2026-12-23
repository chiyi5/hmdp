"""Embedding 客户端（M5-04）。

真实模式：通义 text-embedding-v3，1024 维；批量 10、并发 4、429/5xx 指数退避；
按内容 SHA-256 缓存（默认文件缓存，配置 Redis 时优先 Redis）。
Mock 模式：确定性哈希向量，保证同一文本永远同一向量，离线测试与回归可复现。

缓存键包含模型名与 text_type，避免把“文档向量”误当成“查询向量”复用。
"""

from __future__ import annotations

import asyncio
import hashlib
import json
import math
import os
import random
import threading
import time
from collections import Counter
from pathlib import Path
from typing import Any, Protocol

import httpx

from ..config import Settings
from ..rag.sparse import tokenize

_EMBEDDING_PATH = "/api/v1/services/embeddings/text-embedding/text-embedding"


class EmbeddingError(Exception):
    pass


class EmbeddingProvider(Protocol):
    dimension: int

    async def embed(self, texts: list[str], *, text_type: str = "document") -> list[list[float]]: ...

    def stats(self) -> dict[str, Any]: ...

    async def aclose(self) -> None: ...


class EmbeddingCache:
    """内容寻址缓存：key = sha256(model|text_type|text)，value = 归一化向量。"""

    def __init__(self, directory: str, redis_url: str = "", ttl_seconds: int = 30 * 24 * 3600) -> None:
        self._dir = Path(directory)
        self._path = self._dir / "embeddings.json"
        self._ttl = ttl_seconds
        self._lock = threading.Lock()
        self._entries: dict[str, dict[str, Any]] = {}
        self._redis = None
        self._redis_url = redis_url
        self._load()

    def _load(self) -> None:
        if not self._path.exists():
            return
        try:
            raw = json.loads(self._path.read_text(encoding="utf-8"))
            if isinstance(raw, dict):
                self._entries = raw
        except (json.JSONDecodeError, OSError):
            self._entries = {}

    async def init_redis(self) -> None:
        if not self._redis_url:
            return
        try:
            import redis.asyncio as redis

            client = redis.from_url(self._redis_url, decode_responses=True)
            await client.ping()
            self._redis = client
        except Exception:  # noqa: BLE001 - Redis 不可用时退回文件缓存
            self._redis = None

    @staticmethod
    def key(model: str, text_type: str, text: str) -> str:
        return hashlib.sha256(f"{model}|{text_type}|{text}".encode()).hexdigest()

    async def get(self, key: str) -> list[float] | None:
        if self._redis is not None:
            try:
                raw = await self._redis.get(f"rag:emb:{key}")
                if raw:
                    return json.loads(raw)
            except Exception:  # noqa: BLE001
                self._redis = None
        with self._lock:
            entry = self._entries.get(key)
        if not entry:
            return None
        if entry.get("ts", 0) and time.time() - entry["ts"] > self._ttl:
            return None
        return entry.get("v")

    async def put(self, key: str, vector: list[float], *, persist: bool = True) -> None:
        if self._redis is not None:
            try:
                await self._redis.set(
                    f"rag:emb:{key}",
                    json.dumps(vector, separators=(",", ":")),
                    ex=self._ttl,
                )
            except Exception:  # noqa: BLE001
                self._redis = None
        with self._lock:
            self._entries[key] = {"v": vector, "ts": time.time()}
            if len(self._entries) > 50_000:
                # 简单淘汰：删最旧的一半，避免缓存无限膨胀
                items = sorted(self._entries.items(), key=lambda item: item[1].get("ts", 0))
                self._entries = dict(items[len(items) // 2:])
            if persist:
                self._persist_locked()

    async def flush(self) -> None:
        """批量写入后只落盘一次，避免每个向量都重写整个缓存文件。"""
        with self._lock:
            self._persist_locked()

    def _persist_locked(self) -> None:
        try:
            self._dir.mkdir(parents=True, exist_ok=True)
            tmp = self._path.with_suffix(".tmp")
            tmp.write_text(
                json.dumps(self._entries, ensure_ascii=False, separators=(",", ":")),
                encoding="utf-8",
            )
            os.replace(tmp, self._path)
        except OSError:
            # 缓存写失败不影响主流程
            pass

    async def aclose(self) -> None:
        if self._redis is not None:
            try:
                await self._redis.aclose()
            except Exception:  # noqa: BLE001
                pass
            self._redis = None


class MockEmbeddingProvider:
    """确定性向量：词项 + 字符 bigram 的带符号哈希，L2 归一化。

    它不是语义模型，但在中文语料上与词面重叠强相关，
    足以验证索引、混合检索、引用与降级链路；真实效果由 DASHSCOPE_API_KEY 模式评估。
    """

    def __init__(self, dimension: int = 1024) -> None:
        self.dimension = dimension
        self._cache: dict[str, list[float]] = {}

    def _vector(self, text: str) -> list[float]:
        cached = self._cache.get(text)
        if cached is not None:
            return cached
        vector = [0.0] * self.dimension
        tokens = tokenize(text)
        features = list(tokens)
        compact = "".join(tokens)
        features.extend(compact[i:i + 2] for i in range(max(0, len(compact) - 1)))
        if not features:
            return vector
        counts = Counter(features)
        for feature, tf in counts.items():
            digest = hashlib.blake2b(feature.encode("utf-8"), digest_size=8).digest()
            index = int.from_bytes(digest[:4], "big") % self.dimension
            sign = 1.0 if digest[4] & 1 == 0 else -1.0
            vector[index] += sign * (1.0 + math.log(tf))
        norm = math.sqrt(sum(value * value for value in vector)) or 1.0
        result = [value / norm for value in vector]
        if len(self._cache) >= 2048:
            self._cache.clear()
        self._cache[text] = result
        return result

    async def embed(self, texts: list[str], *, text_type: str = "document") -> list[list[float]]:
        return [self._vector(text) for text in texts]

    def stats(self) -> dict[str, Any]:
        return {"mode": "mock", "dimension": self.dimension, "model": "mock-hash-1024"}

    async def aclose(self) -> None:
        return None


class DashScopeEmbeddingProvider:
    def __init__(self, settings: Settings, cache: EmbeddingCache) -> None:
        self.dimension = settings.embedding_dimensions
        self._model = settings.embedding_model
        self._api_key = settings.dashscope_api_key
        self._url = settings.dashscope_base_url.rstrip("/") + _EMBEDDING_PATH
        self._batch_size = max(1, settings.embedding_batch_size)
        self._concurrency = max(1, settings.embedding_concurrency)
        self._timeout = settings.embedding_timeout_seconds
        self._max_retries = settings.embedding_max_retries
        self._cache = cache
        self._client = httpx.AsyncClient(timeout=self._timeout, trust_env=False)
        self._semaphore = asyncio.Semaphore(self._concurrency)
        self._stats = {"calls": 0, "cacheHits": 0, "tokens": 0, "failures": 0}

    async def embed(self, texts: list[str], *, text_type: str = "document") -> list[list[float]]:
        if not texts:
            return []
        results: list[list[float] | None] = [None] * len(texts)
        missing: list[tuple[int, str]] = []
        for index, text in enumerate(texts):
            cached = await self._cache.get(self._cache.key(self._model, text_type, text))
            if cached is not None:
                results[index] = cached
                self._stats["cacheHits"] += 1
            else:
                missing.append((index, text))

        batches = [missing[i:i + self._batch_size] for i in range(0, len(missing), self._batch_size)]
        if batches:
            async def run(batch: list[tuple[int, str]]) -> None:
                async with self._semaphore:
                    vectors, tokens = await self._embed_batch([text for _, text in batch], text_type)
                self._stats["tokens"] += tokens
                for (position, text), vector in zip(batch, vectors, strict=False):
                    results[position] = vector
                    await self._cache.put(
                        self._cache.key(self._model, text_type, text), vector, persist=False
                    )

            await asyncio.gather(*(run(batch) for batch in batches))
            await self._cache.flush()

        final: list[list[float]] = []
        for vector in results:
            if vector is None:  # pragma: no cover - gather 成功时不会发生
                raise EmbeddingError("embedding 结果缺失")
            if len(vector) != self.dimension:
                raise EmbeddingError(f"向量维度不符：期望 {self.dimension}，实际 {len(vector)}")
            final.append(vector)
        return final

    async def _embed_batch(self, texts: list[str], text_type: str) -> tuple[list[list[float]], int]:
        payload = {
            "model": self._model,
            "input": {"texts": texts},
            "parameters": {"dimension": self.dimension, "text_type": text_type},
        }
        headers = {"Authorization": f"Bearer {self._api_key}", "Content-Type": "application/json"}
        last_error: Exception | None = None
        for attempt in range(self._max_retries + 1):
            started = time.perf_counter()
            try:
                response = await self._client.post(self._url, json=payload, headers=headers)
                self._stats["calls"] += 1
                if response.status_code == 429 or response.status_code >= 500:
                    raise EmbeddingError(f"DashScope 暂时不可用：HTTP {response.status_code}")
                if response.status_code != 200:
                    raise EmbeddingError(f"DashScope 返回 HTTP {response.status_code}: {response.text[:200]}")
                body = response.json()
                items = sorted(
                    (body.get("output") or {}).get("embeddings") or [],
                    key=lambda item: item.get("text_index", 0),
                )
                vectors = [item.get("embedding") or [] for item in items]
                if len(vectors) != len(texts):
                    raise EmbeddingError(f"embedding 数量不符：{len(vectors)} != {len(texts)}")
                tokens = int((body.get("usage") or {}).get("total_tokens") or 0)
                _ = time.perf_counter() - started
                return vectors, tokens
            except (httpx.HTTPError, EmbeddingError, ValueError) as exc:
                last_error = exc
                if attempt >= self._max_retries:
                    break
                delay = (2 ** attempt) * 0.3 + random.uniform(0, 0.2)
                await asyncio.sleep(delay)
        self._stats["failures"] += 1
        raise EmbeddingError(f"embedding 失败：{last_error}")

    def stats(self) -> dict[str, Any]:
        return {"mode": "real", "model": self._model, "dimension": self.dimension, **self._stats}

    async def aclose(self) -> None:
        await self._client.aclose()
        await self._cache.aclose()


def create_embedding_provider(settings: Settings) -> EmbeddingProvider:
    mode = settings.embedding_mode
    if mode == "auto":
        mode = "real" if settings.dashscope_api_key.strip() else "mock"
    if mode == "real":
        if not settings.dashscope_api_key.strip():
            raise EmbeddingError("EMBEDDING_MODE=real 但 DASHSCOPE_API_KEY 为空")
        cache = EmbeddingCache(
            settings.embedding_cache_dir,
            redis_url=settings.embedding_cache_redis_url,
            ttl_seconds=settings.embedding_cache_ttl_seconds,
        )
        return DashScopeEmbeddingProvider(settings, cache)
    return MockEmbeddingProvider(settings.embedding_dimensions)
