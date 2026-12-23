from __future__ import annotations

import math

import pytest

from app.clients.embedding import (
    DashScopeEmbeddingProvider,
    EmbeddingCache,
    MockEmbeddingProvider,
)
from app.config import Settings


def test_mock_embedding_is_deterministic_and_normalized():
    provider = MockEmbeddingProvider(dimension=64)
    import asyncio

    first = asyncio.run(provider.embed(["水煮鱼好吃"]))[0]
    second = asyncio.run(provider.embed(["水煮鱼好吃"]))[0]
    assert first == second
    assert len(first) == 64
    assert math.isclose(math.sqrt(sum(value * value for value in first)), 1.0, rel_tol=1e-6)
    assert any(value != 0 for value in first)


def test_mock_embedding_differs_for_different_text():
    provider = MockEmbeddingProvider(dimension=64)
    import asyncio

    a, b = asyncio.run(provider.embed(["水煮鱼", "咖啡店"]))
    assert a != b


def test_embedding_cache_roundtrip(tmp_path):
    cache = EmbeddingCache(str(tmp_path), ttl_seconds=3600)
    import asyncio

    key = cache.key("model", "document", "文本")
    assert asyncio.run(cache.get(key)) is None
    asyncio.run(cache.put(key, [0.1, 0.2, 0.3]))
    assert asyncio.run(cache.get(key)) == [0.1, 0.2, 0.3]
    # 重新加载后缓存仍在
    reloaded = EmbeddingCache(str(tmp_path), ttl_seconds=3600)
    assert asyncio.run(reloaded.get(key)) == [0.1, 0.2, 0.3]


def test_dashboard_embedding_batches_and_cache(tmp_path):
    settings = Settings(
        llm_mode="mock",
        dashscope_api_key="test-key",
        embedding_dimensions=8,
        embedding_batch_size=2,
        embedding_concurrency=2,
        embedding_cache_dir=str(tmp_path),
    )
    cache = EmbeddingCache(str(tmp_path))
    provider = DashScopeEmbeddingProvider(settings, cache)

    calls = {"count": 0, "texts": 0}

    async def fake_batch(texts, text_type):
        calls["count"] += 1
        calls["texts"] += len(texts)
        return ([[float(index + 1)] * 8 for index, _ in enumerate(texts)], 10)

    provider._embed_batch = fake_batch  # type: ignore[assignment]

    import asyncio

    vectors = asyncio.run(provider.embed(["a", "b", "c"]))
    assert len(vectors) == 3
    assert calls == {"count": 2, "texts": 3}
    # 第二次全部命中缓存，不再调用远端
    again = asyncio.run(provider.embed(["a", "b", "c"]))
    assert again == vectors
    assert calls == {"count": 2, "texts": 3}
    assert provider.stats()["cacheHits"] == 3
    # 批量写入后只落盘一次，重启进程仍能命中
    reloaded = EmbeddingCache(str(tmp_path))
    key = reloaded.key("text-embedding-v3", "document", "a")
    assert asyncio.run(reloaded.get(key)) == vectors[0]


def test_real_mode_without_key_raises():
    from app.clients.embedding import EmbeddingError, create_embedding_provider

    settings = Settings(llm_mode="mock", embedding_mode="real", dashscope_api_key="")
    with pytest.raises(EmbeddingError):
        create_embedding_provider(settings)
