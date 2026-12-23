from __future__ import annotations

import asyncio

from qdrant_client import models

from app.clients.qdrant import QdrantKnowledgeStore
from app.config import Settings
from app.rag.sparse import encode_sparse


def local_settings(**overrides) -> Settings:
    values = {
        "llm_mode": "mock",
        "qdrant_mode": "local",
        "embedding_dimensions": 8,
        "qdrant_collection_base": "test_knowledge",
        "qdrant_collection": "test_knowledge_current",
    }
    values.update(overrides)
    return Settings(**values)


def point(point_id: str, dense: list[float], sparse: dict, payload: dict) -> dict:
    return {
        "id": point_id,
        "dense": dense,
        "sparse": encode_sparse(sparse),
        "payload": payload,
    }


def test_collection_upsert_query_filter_and_delete():
    store = QdrantKnowledgeStore(local_settings())

    async def scenario():
        await store.ensure_collection()
        await store.switch_alias("test_knowledge")
        await store.upsert(
            [
                point(
                    "11111111-1111-1111-1111-111111111111",
                    [1.0, 0, 0, 0, 0, 0, 0, 0],
                    {1: 1.0, 2: 0.5},
                    {
                        "doc_type": "shop",
                        "source_id": 12,
                        "shop_id": 12,
                        "type_id": 3,
                        "avg_price": 88,
                        "city": "上海",
                        "text": "蜀香园招牌菜水煮鱼",
                        "content_hash": "a" * 64,
                    },
                ),
                point(
                    "22222222-2222-2222-2222-222222222222",
                    [0, 1.0, 0, 0, 0, 0, 0, 0],
                    {3: 1.0},
                    {
                        "doc_type": "blog",
                        "source_id": 7,
                        "shop_id": 99,
                        "avg_price": 120,
                        "city": "上海",
                        "text": "咖啡店探店",
                        "content_hash": "b" * 64,
                    },
                ),
            ]
        )
        assert await store.count() == 2
        assert await store.existing_hash("shop", 12) == "a" * 64

        query_filter = models.Filter(
            must=[models.FieldCondition(key="shop_id", match=models.MatchValue(value=12))]
        )
        results = await store.query_hybrid(
            dense=[1.0, 0, 0, 0, 0, 0, 0, 0],
            sparse=encode_sparse({1: 1.0}),
            query_filter=query_filter,
            dense_limit=10,
            sparse_limit=10,
            limit=10,
        )
        assert [str(item.id) for item in results] == ["11111111-1111-1111-1111-111111111111"]

        await store.delete_source("shop", 12)
        assert await store.count() == 1
        assert await store.existing_hash("shop", 12) is None
        await store.aclose()

    asyncio.run(scenario())


def test_alias_switch_is_atomic_and_old_collection_kept():
    store = QdrantKnowledgeStore(local_settings())

    async def scenario():
        await store.ensure_collection("test_knowledge")
        await store.switch_alias("test_knowledge")
        await store.ensure_collection("test_knowledge_next")
        await store.switch_alias("test_knowledge_next")
        assert await store.active_collection() == "test_knowledge_next"
        client = await store.client()
        names = {item.name for item in (await client.get_collections()).collections}
        assert {"test_knowledge", "test_knowledge_next"} <= names
        await store.aclose()

    asyncio.run(scenario())
