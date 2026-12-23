from __future__ import annotations

import asyncio

from app.clients.embedding import MockEmbeddingProvider
from app.clients.qdrant import QdrantKnowledgeStore
from app.config import Settings
from app.domain import ToolResult
from app.rag.ingest import RagIndexer
from app.rag.keyword_index import KeywordIndex
from app.rag.sparse import Bm25Encoder


class FakeRagJava:
    def __init__(self, docs: dict[tuple[str, int], dict]) -> None:
        self.docs = docs
        self.statuses: list[dict] = []
        self.list_calls = 0

    async def get_rag_doc(self, token, doc_type, source_id, *, trace_id=""):
        doc = self.docs.get((doc_type, source_id))
        if doc is None:
            return ToolResult(
                tool="get_rag_doc", ok=False, code="NOT_FOUND", message="不存在"
            )
        return ToolResult(tool="get_rag_doc", ok=True, data=doc)

    async def report_rag_status(self, token, items, *, trace_id=""):
        self.statuses.extend(items)
        return ToolResult(tool="report_rag_status", ok=True, data={"changed": len(items)})

    async def list_rag_docs(self, token, doc_type, *, updated_after=None, page=1, size=100, trace_id=""):
        self.list_calls += 1
        items = [doc for (kind, _), doc in self.docs.items() if kind == doc_type]
        return ToolResult(
            tool="list_rag_docs",
            ok=True,
            data={"items": items, "page": page, "size": size, "total": len(items), "hasMore": False},
        )


class CountingEmbedding(MockEmbeddingProvider):
    def __init__(self, dimension: int) -> None:
        super().__init__(dimension)
        self.calls = 0
        self.texts = 0

    async def embed(self, texts, *, text_type="document"):
        self.calls += 1
        self.texts += len(texts)
        return await super().embed(texts, text_type=text_type)


def shop_doc(source_id: int = 12, content: str = "店铺：蜀香园\n招牌菜水煮鱼，人均 88 元。") -> dict:
    return {
        "docType": "shop",
        "sourceId": source_id,
        "version": 1000,
        "updatedAt": "2026-11-24T10:00:00",
        "content": content,
        "meta": {"title": "蜀香园", "shop_id": source_id, "type_id": 3, "city": "上海", "avg_price": 88},
    }


def build(tmp_path):
    settings = Settings(
        llm_mode="mock",
        qdrant_mode="local",
        embedding_mode="mock",
        embedding_dimensions=16,
        embedding_cache_dir=str(tmp_path / "cache"),
        rag_keyword_fallback_path=str(tmp_path / "keyword.json"),
        qdrant_collection_base="test_ingest",
        qdrant_collection="test_ingest_current",
    )
    store = QdrantKnowledgeStore(settings)
    embedder = CountingEmbedding(16)
    keyword = KeywordIndex(str(tmp_path / "keyword.json"))
    java = FakeRagJava({("shop", 12): shop_doc()})
    indexer = RagIndexer(settings, store, embedder, keyword, java)  # type: ignore[arg-type]
    return settings, store, embedder, keyword, java, indexer


def test_upsert_skip_unchanged_update_and_delete(tmp_path):
    _, store, embedder, keyword, java, indexer = build(tmp_path)

    async def scenario():
        first = await indexer.sync("shop", 12, "UPSERT", "token")
        assert first["op"] == "upsert"
        assert await store.count() == 1
        assert keyword.count() == 1
        assert embedder.texts == 1
        assert java.statuses[-1]["status"] == 1
        assert java.statuses[-1]["chunkCount"] == 1
        point_hash = await store.existing_hash("shop", 12)
        assert point_hash and len(point_hash) == 64

        # 内容未变：跳过 embedding，不产生重复点
        second = await indexer.sync("shop", 12, "UPSERT", "token")
        assert second["op"] == "skipped"
        assert await store.count() == 1
        assert embedder.texts == 1
        assert keyword.count() == 1

        # 内容变更：版本更新，旧点被替换
        java.docs[("shop", 12)] = shop_doc(
            content="店铺：蜀香园\n新招牌菜是毛血旺，人均 98 元。"
        )
        java.docs[("shop", 12)]["version"] = 2000
        third = await indexer.sync("shop", 12, "UPSERT", "token")
        assert third["op"] == "upsert"
        assert await store.count() == 1
        assert keyword.count() == 1
        assert embedder.texts == 2
        new_hash = await store.existing_hash("shop", 12)
        assert new_hash != point_hash

        # 删除：向量与关键词都消失，状态回写 status=0
        deleted = await indexer.sync("shop", 12, "DELETE", "token")
        assert deleted["op"] == "delete"
        assert await store.count() == 0
        assert keyword.count() == 0
        assert java.statuses[-1]["status"] == 0
        await store.aclose()

    asyncio.run(scenario())


def test_faq_and_comment_documents_index(tmp_path):
    _, store, _, keyword, java, indexer = build(tmp_path)
    java.docs[("faq", 4)] = {
        "docType": "faq",
        "sourceId": 4,
        "version": 1,
        "content": "问题：券怎么用？\n答案：结算时选择可用券。\n分类：voucher",
        "meta": {"title": "券怎么用？", "category": "voucher"},
    }
    comment_lines = "\n".join(f"- {index}. 味道不错" for index in range(1, 25))
    java.docs[("comment", 12)] = {
        "docType": "comment",
        "sourceId": 12,
        "version": 1,
        "content": "店铺ID：12 的用户评价：\n" + comment_lines,
        "meta": {"title": "店铺ID 12 的用户评价", "shop_id": 12},
    }

    async def scenario():
        await indexer.sync("faq", 4, "UPSERT", "token")
        await indexer.sync("comment", 12, "UPSERT", "token")
        assert await store.count() == 3  # faq 1 块 + 评论 2 块
        assert keyword.count() == 3
        await store.aclose()

    asyncio.run(scenario())


def test_rebuild_switches_alias_and_keeps_old_collection(tmp_path):
    _, store, _, keyword, java, indexer = build(tmp_path)
    java.docs[("blog", 7)] = {
        "docType": "blog",
        "sourceId": 7,
        "version": 1,
        "content": "探店标题：火锅记\n正文：毛肚很新鲜，锅底够辣。",
        "meta": {"title": "火锅记", "shop_id": 12},
    }

    async def scenario():
        await indexer.initialize()
        result = await indexer.rebuild("token")
        assert result["documents"] == 2
        assert result["chunks"] == 2
        assert "_next_" in result["collection"]
        assert await store.active_collection() == result["collection"]
        assert keyword.count() == 2
        client = await store.client()
        names = {item.name for item in (await client.get_collections()).collections}
        assert "test_ingest" in names
        assert result["collection"] in names
        await store.aclose()

    asyncio.run(scenario())


def test_encoder_state_is_persisted(tmp_path):
    _, store, _, _, _, indexer = build(tmp_path)

    async def scenario():
        await indexer.sync("shop", 12, "UPSERT", "token")
        assert Bm25Encoder.load(tmp_path / "cache" / "bm25.json").doc_count >= 1
        await store.aclose()

    asyncio.run(scenario())
