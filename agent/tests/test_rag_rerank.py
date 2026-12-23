"""真实重排客户端：请求格式、失败统计与地域切换。"""

from __future__ import annotations

import asyncio
import json

import httpx
import pytest

from app.config import Settings
from app.rag.rerank import DashScopeReranker, MockReranker
from app.rag.retriever import RagRetriever


def reranker(handler, **overrides) -> DashScopeReranker:
    settings = Settings(llm_mode="mock", dashscope_api_key="k", **overrides)
    instance = DashScopeReranker(settings)
    instance._client = httpx.AsyncClient(transport=httpx.MockTransport(handler))
    return instance


async def test_request_and_sorted_scores():
    seen: list[httpx.Request] = []

    def handler(request: httpx.Request) -> httpx.Response:
        seen.append(request)
        results = [{"index": 0, "relevance_score": 0.1}, {"index": 1, "relevance_score": 0.9}]
        return httpx.Response(200, json={"output": {"results": results}})

    client = reranker(handler, dashscope_base_url="https://dashscope-intl.aliyuncs.com/")
    assert await client.rerank("火锅", ["咖啡店", "火锅店"], 2) == [(1, 0.9), (0, 0.1)]
    assert seen[0].url.host == "dashscope-intl.aliyuncs.com"
    body = json.loads(seen[0].content)
    assert body["model"] == "qwen3-rerank"  # gte-rerank 已下线，不能再作为默认值
    assert body["input"] == {"query": "火锅", "documents": ["咖啡店", "火锅店"]}


@pytest.mark.parametrize(
    "response",
    [
        httpx.Response(400, json={"code": "ModelNotFound", "message": "model offline"}),
        httpx.Response(200, json={"output": {}}),
    ],
)
async def test_failure_is_counted_with_reason(response):
    client = reranker(lambda request: response)
    with pytest.raises(RuntimeError):
        await client.rerank("火锅", ["火锅店"], 1)
    stats = client.stats()
    assert stats["failures"] == 1
    assert stats["lastError"]


@pytest.mark.parametrize(
    ("configured", "expected"), [(None, ["1"]), (0.2, ["1", "2"]), (0.0, ["1", "2", "3"])]
)
async def test_threshold_follows_reranker_unless_configured(configured, expected):
    class FixedReranker:
        min_relevance = 0.5

        async def rerank(self, query, documents, top_k):
            return [(0, 0.7), (1, 0.4), (2, 0.1)]

    settings = Settings(llm_mode="mock", rag_min_relevance=configured)
    retriever = RagRetriever(settings, None, None, FixedReranker(), None, None)
    docs = [{"id": str(n), "score": 0.5, "payload": {"text": "店"}} for n in (1, 2, 3)]
    assert [doc["id"] for doc in await retriever._rerank("火锅", docs, 3, {})] == expected


def test_real_and_mock_rerankers_have_separate_thresholds():
    assert MockReranker.min_relevance == 0.05
    assert DashScopeReranker.min_relevance == 0.5


async def test_retriever_counts_timeouts_cancelled_from_outside():
    class SlowReranker:
        async def rerank(self, query, documents, top_k):
            await asyncio.sleep(1)

        def stats(self):
            return {"mode": "real"}

    settings = Settings(llm_mode="mock", rerank_timeout_ms=10)
    retriever = RagRetriever(settings, None, None, SlowReranker(), None, None)
    docs = [{"id": "1", "score": 0.5, "payload": {"text": "火锅店"}}]
    assert await retriever._rerank("火锅", docs, 1, {}) == docs  # 降级为融合排序
    assert retriever.rerank_fallbacks == 1
    assert retriever.last_rerank_error
