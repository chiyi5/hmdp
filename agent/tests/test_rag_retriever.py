from __future__ import annotations

import asyncio

import pytest

from app.clients.embedding import MockEmbeddingProvider
from app.clients.qdrant import QdrantKnowledgeStore, QdrantUnavailable
from app.config import Settings
from app.rag.keyword_index import KeywordIndex
from app.rag.rerank import MockReranker
from app.rag.retriever import RagRetriever, _positive_int
from app.rag.sparse import Bm25Encoder
from tests.test_rag_ingest import FakeRagJava, shop_doc  # noqa: F401


def build(tmp_path, **overrides):
    values = {
        "llm_mode": "mock",
        "qdrant_mode": "local",
        "embedding_mode": "mock",
        "embedding_dimensions": 32,
        "embedding_cache_dir": str(tmp_path / "cache"),
        "rag_keyword_fallback_path": str(tmp_path / "keyword.json"),
        "qdrant_collection_base": "test_retrieve",
        "qdrant_collection": "test_retrieve_current",
        "rerank_mode": "mock",
        "rag_top_k": 3,
    }
    values.update(overrides)
    settings = Settings(**values)
    store = QdrantKnowledgeStore(settings)
    embedder = MockEmbeddingProvider(settings.embedding_dimensions)
    keyword = KeywordIndex(settings.rag_keyword_fallback_path)
    encoder = Bm25Encoder()
    retriever = RagRetriever(settings, store, embedder, MockReranker(500), keyword, encoder)
    return settings, store, keyword, encoder, retriever


async def populate(store, keyword, encoder, docs):
    from app.rag.ingest import RagIndexer

    java = FakeRagJava({(doc["docType"], doc["sourceId"]): doc for doc in docs})
    settings = store._settings  # type: ignore[attr-defined]
    embedder = MockEmbeddingProvider(settings.embedding_dimensions)
    indexer = RagIndexer(settings, store, embedder, keyword, java)  # type: ignore[arg-type]
    await indexer.initialize()
    for doc in docs:
        await indexer.sync(doc["docType"], doc["sourceId"], "UPSERT", "token")
    return indexer


def test_hybrid_retrieval_returns_grounded_documents(tmp_path):
    settings, store, keyword, encoder, retriever = build(tmp_path)
    docs = [
        shop_doc(12, "店铺：蜀香园\n招牌菜水煮鱼，毛肚很新鲜，人均 88 元。"),
        shop_doc(13, "店铺：静安咖啡\n环境安静适合办公，人均 60 元。"),
        {
            "docType": "faq",
            "sourceId": 5,
            "version": 1,
            "content": "问题：秒杀重复点击会扣两次钱吗？\n答案：不会，幂等拦截。",
            "meta": {"title": "秒杀重复点击会扣两次钱吗？", "category": "seckill"},
        },
    ]

    async def scenario():
        indexer = await populate(store, keyword, encoder, docs)
        retriever.use_encoder(indexer.encoder)
        results = await retriever.retrieve("水煮鱼 招牌菜")
        assert results
        assert results[0]["payload"]["doc_type"] == "shop"
        assert results[0]["payload"]["source_id"] == 12
        assert retriever.last_mode == "hybrid"

        # shop_id 过滤
        filtered = await retriever.retrieve("咖啡", filters={"shop_id": 999})
        assert filtered == []
        # 非法过滤只丢弃条件，不制造空结果
        invalid = await retriever.retrieve("水煮鱼", filters={"shop_id": "abc", "max_avg_price": -5})
        assert invalid
        await store.aclose()

    asyncio.run(scenario())


def test_qdrant_failure_falls_back_to_keyword_index(tmp_path):
    settings, store, keyword, encoder, retriever = build(tmp_path)
    docs = [shop_doc(12, "店铺：蜀香园\n招牌菜水煮鱼，毛肚很新鲜。")]

    async def scenario():
        indexer = await populate(store, keyword, encoder, docs)
        retriever.use_encoder(indexer.encoder)

        async def broken(**kwargs):
            raise QdrantUnavailable("qdrant down")

        retriever._store.query_hybrid = broken  # type: ignore[assignment]
        results = await retriever.retrieve("水煮鱼")
        assert results
        assert results[0]["source"] == "keyword-fallback"
        assert results[0]["payload"]["text"].find("水煮鱼") >= 0
        assert retriever.last_mode == "keyword-fallback"
        await store.aclose()

    asyncio.run(scenario())


def test_rerank_timeout_keeps_rrf_order(tmp_path):
    settings, store, keyword, encoder, retriever = build(tmp_path, rerank_timeout_ms=0)
    retriever._reranker = MockReranker(0)
    docs = [shop_doc(12, "店铺：蜀香园\n招牌菜水煮鱼。")]

    async def scenario():
        indexer = await populate(store, keyword, encoder, docs)
        retriever.use_encoder(indexer.encoder)
        results = await retriever.retrieve("水煮鱼")
        assert results
        # 重排降级后越界无关查询仍会被兜底相关度防线拦截，避免拿稠密近邻硬答
        unrelated = await retriever.retrieve("明天美股纳斯达克大盘走势预测")
        assert unrelated == []
        await store.aclose()

    asyncio.run(scenario())


@pytest.mark.parametrize(
    "value,expected",
    [(1, True), ("2", True), (0, False), (-1, False), ("x", False), (True, False), (None, False)],
)
def test_positive_int(value, expected):
    assert _positive_int(value) is expected
