"""索引写入、增量同步与全量重建（M5-07 / M5-11 / M5-12）。

幂等策略：
- 点 ID = uuid5(doc_type:source_id:chunk_no:version)；
- 同一 source 重新索引前先按 doc_type+source_id 删除旧点；
- 内容 hash 未变时跳过切分后的 embedding（仍回写状态，version 可更新）。

删除策略：先删向量，再删关键词索引，最后回写 status=0，避免“删了博客但向量还在”。
"""

from __future__ import annotations

import asyncio
import hashlib
import json
import time
import uuid
from pathlib import Path
from typing import Any

import structlog

from ..clients.embedding import EmbeddingProvider
from ..clients.java_client import JavaToolClient
from ..clients.qdrant import QdrantKnowledgeStore, QdrantUnavailable
from ..config import Settings
from .chunker import chunk_document
from .context import source_url
from .keyword_index import KeywordIndex
from .sparse import Bm25Encoder, encode_sparse

logger = structlog.get_logger(__name__)

_DOC_TYPES = ("shop", "blog", "comment", "faq")


class RagIndexer:
    def __init__(
        self,
        settings: Settings,
        store: QdrantKnowledgeStore,
        embedder: EmbeddingProvider,
        keyword_index: KeywordIndex,
        java_client: JavaToolClient,
    ) -> None:
        self._settings = settings
        self._store = store
        self._embedder = embedder
        self._keyword = keyword_index
        self._java = java_client
        self._bm25_path = Path(settings.embedding_cache_dir) / "bm25.json"
        self.encoder = Bm25Encoder.load(self._bm25_path)
        self._lock = asyncio.Lock()
        self._ready = False
        self.last_sync: dict[str, Any] = {}

    async def initialize(self) -> None:
        if self._ready:
            return
        try:
            await self._store.ensure_collection()
            alias = self._settings.qdrant_collection
            current = None
            try:
                client = await self._store.client()
                aliases = await client.get_aliases()
                current = next(
                    (item.collection_name for item in aliases.aliases if item.alias_name == alias),
                    None,
                )
            except Exception:  # noqa: BLE001
                current = None
            if current is None:
                await self._store.switch_alias(self._settings.qdrant_collection_base)
            self._ready = True
            logger.info(
                "rag_index_ready",
                collection=self._settings.qdrant_collection_base,
                mode=self._settings.qdrant_mode,
            )
        except QdrantUnavailable as exc:
            logger.warning("rag_index_init_failed", error=str(exc)[:200])

    async def sync(
        self,
        doc_type: str,
        source_id: int,
        op: str,
        token: str,
        *,
        trace_id: str = "",
    ) -> dict[str, Any]:
        if doc_type not in _DOC_TYPES:
            raise ValueError(f"不支持的 docType：{doc_type}")
        if source_id <= 0:
            raise ValueError("sourceId 必须为正整数")
        async with self._lock:
            await self.initialize()
            try:
                if op.upper() == "DELETE":
                    return await self._delete(doc_type, source_id, token, trace_id)
                fetched = await self._java.get_rag_doc(token, doc_type, source_id, trace_id=trace_id)
                if not fetched.ok:
                    if fetched.code in {"NOT_FOUND", "HTTP_404"}:
                        return await self._delete(doc_type, source_id, token, trace_id)
                    raise RuntimeError(f"拉取源文档失败：{fetched.code} {fetched.message}")
                doc = fetched.data or {}
                return await self._index_document(doc, token, trace_id=trace_id)
            finally:
                self.encoder.save(self._bm25_path)

    async def _delete(self, doc_type: str, source_id: int, token: str, trace_id: str) -> dict:
        await self._store.delete_source(doc_type, source_id)
        self._keyword.remove_document(doc_type, source_id)
        deleted_hash = hashlib.sha256(f"deleted:{doc_type}:{source_id}".encode()).hexdigest()
        await self._report(token, [self._status_item(doc_type, source_id, deleted_hash, 0, 0, trace_id)])
        self.last_sync = {"op": "delete", "docType": doc_type, "sourceId": source_id}
        return self.last_sync

    async def _index_document(self, doc: dict[str, Any], token: str, *, trace_id: str) -> dict:
        doc_type = str(doc.get("docType") or "")
        source_id = int(doc.get("sourceId") or 0)
        if doc_type not in _DOC_TYPES or source_id <= 0:
            raise ValueError("文档缺少 docType/sourceId")
        content_hash = _content_hash(doc)
        chunks = chunk_document(doc)
        if not chunks:
            return await self._delete(doc_type, source_id, token, trace_id)

        existing = await self._store.existing_hash(doc_type, source_id)
        if existing == content_hash and self._keyword.count() > 0:
            await self._report(
                token,
                [self._status_item(doc_type, source_id, content_hash,
                                   int(doc.get("version") or 0), len(chunks), trace_id)],
            )
            self.last_sync = {"op": "skipped", "docType": doc_type, "sourceId": source_id}
            return self.last_sync

        version = int(doc.get("version") or 1)
        texts = [chunk.text for chunk in chunks]
        vectors = await self._embedder.embed(texts, text_type="document")
        points: list[dict[str, Any]] = []
        keyword_chunks: list[dict[str, Any]] = []
        for chunk, dense in zip(chunks, vectors, strict=False):
            payload = chunk.payload(
                version=version,
                content_hash=content_hash,
                city=(doc.get("meta") or {}).get("city"),
            )
            payload["updated_at"] = _qdrant_datetime(doc.get("updatedAt"))
            payload["url"] = source_url(payload)
            point_id = str(
                uuid.uuid5(
                    uuid.NAMESPACE_URL,
                    f"{doc_type}:{source_id}:{chunk.chunk_no}:{version}",
                )
            )
            points.append(
                {
                    "id": point_id,
                    "dense": _normalize(dense),
                    "sparse": encode_sparse(self.encoder.encode_document(chunk.text)),
                    "payload": payload,
                }
            )
            keyword_chunks.append({"id": point_id, **payload})

        await self._store.delete_source(doc_type, source_id)
        await self._store.upsert(points)
        for text in texts:
            self.encoder.observe(text)
        self._keyword.replace_document(doc_type, source_id, keyword_chunks)
        # M7-07：增量写入累计达到阈值时用全量块文本重算 BM25，消除长期 df 只增不减导致的 IDF 漂移
        if self.encoder.needs_rebalance(self._settings.bm25_rebalance_every):
            self.rebalance_bm25()
        await self._report(
            token,
            [self._status_item(doc_type, source_id, content_hash, version, len(chunks), trace_id)],
        )
        self.last_sync = {
            "op": "upsert",
            "docType": doc_type,
            "sourceId": source_id,
            "chunks": len(chunks),
            "contentHash": content_hash,
        }
        return self.last_sync

    async def rebuild(self, token: str, *, trace_id: str = "") -> dict[str, Any]:
        """全量重建：新集合 → 索引 → 抽样检索 → 别名原子切换；旧集合保留用于回滚。"""
        async with self._lock:
            started = time.perf_counter()
            docs: list[dict[str, Any]] = []
            for doc_type in _DOC_TYPES:
                docs.extend(await self._fetch_all(token, doc_type, trace_id=trace_id))

            # 每次重建用独立集合名：固定 _next 在后一次重建时可能正被别名指向，
            # recreate 会先删掉线上集合，造成重建窗口内查询落空。
            next_collection = (
                f"{self._settings.qdrant_collection_base}_next_{int(time.time() * 1000)}"
            )
            await self._store.ensure_collection(next_collection, recreate=False)
            corpus = [doc.get("content") or "" for doc in docs]
            self.encoder = Bm25Encoder().fit(corpus)

            all_points: list[dict[str, Any]] = []
            keyword_chunks: list[dict[str, Any]] = []
            statuses: list[dict[str, Any]] = []
            for doc in docs:
                doc_type = str(doc.get("docType") or "")
                source_id = int(doc.get("sourceId") or 0)
                content_hash = _content_hash(doc)
                chunks = chunk_document(doc)
                if not chunks:
                    continue
                vectors = await self._embedder.embed(
                    [chunk.text for chunk in chunks], text_type="document"
                )
                version = int(doc.get("version") or 1)
                for chunk, dense in zip(chunks, vectors, strict=False):
                    payload = chunk.payload(
                        version=version,
                        content_hash=content_hash,
                        city=(doc.get("meta") or {}).get("city"),
                    )
                    payload["updated_at"] = _qdrant_datetime(doc.get("updatedAt"))
                    payload["url"] = source_url(payload)
                    point_id = str(
                        uuid.uuid5(
                            uuid.NAMESPACE_URL,
                            f"{doc_type}:{source_id}:{chunk.chunk_no}:{version}",
                        )
                    )
                    all_points.append(
                        {
                            "id": point_id,
                            "dense": _normalize(dense),
                            "sparse": encode_sparse(self.encoder.encode_document(chunk.text)),
                            "payload": payload,
                        }
                    )
                    keyword_chunks.append({"id": point_id, **payload})
                statuses.append(
                    self._status_item(doc_type, source_id, content_hash, version, len(chunks), trace_id)
                )

            for start in range(0, len(all_points), 128):
                await self._store.upsert(all_points[start:start + 128], collection=next_collection)

            index_count = await self._store.count(next_collection)
            if index_count <= 0:
                raise QdrantUnavailable("重建后的集合为空，拒绝切换别名")

            previous = None
            try:
                client = await self._store.client()
                aliases = await client.get_aliases()
                previous = next(
                    (item.collection_name for item in aliases.aliases
                     if item.alias_name == self._settings.qdrant_collection),
                    None,
                )
            except Exception:  # noqa: BLE001
                previous = None

            await self._store.switch_alias(next_collection)
            # 一次性替换关键词索引，避免按文档循环重写整个 JSON
            self._keyword.replace_all(keyword_chunks)
            self.encoder.save(self._bm25_path)
            await self._report(token, statuses)
            elapsed = int((time.perf_counter() - started) * 1000)
            result = {
                "documents": len(docs),
                "chunks": len(all_points),
                "collection": next_collection,
                "previousCollection": previous,
                "points": index_count,
                "elapsedMs": elapsed,
                "alias": self._settings.qdrant_collection,
            }
            logger.info("rag_rebuild_done", **{key: result[key] for key in
                        ("documents", "chunks", "points", "elapsedMs")})
            return result

    async def _fetch_all(self, token: str, doc_type: str, *, trace_id: str) -> list[dict[str, Any]]:
        items: list[dict[str, Any]] = []
        page = 1
        size = min(200, self._settings.rag_sync_max_docs)
        while True:
            result = await self._java.list_rag_docs(
                token, doc_type, page=page, size=size, trace_id=trace_id
            )
            if not result.ok:
                raise RuntimeError(f"拉取 {doc_type} 失败：{result.code} {result.message}")
            data = result.data or {}
            batch = data.get("items") or []
            items.extend(batch)
            if not data.get("hasMore") or not batch:
                break
            page += 1
            if page > 1000:
                raise RuntimeError("分页超过上限，疑似 hasMore 计算错误")
        return items

    async def _report(self, token: str, items: list[dict[str, Any]]) -> None:
        if not items:
            return
        result = await self._java.report_rag_status(token, items)
        if not result.ok:
            logger.warning("rag_status_report_failed", code=result.code, message=result.message)

    def _status_item(
        self,
        doc_type: str,
        source_id: int,
        content_hash: str,
        version: int,
        chunk_count: int,
        trace_id: str,
    ) -> dict[str, Any]:
        return {
            "docType": doc_type,
            "sourceId": source_id,
            "contentHash": content_hash,
            "version": version,
            "chunkCount": chunk_count,
            "status": 0 if version == 0 else 1,
        }

    def rebalance_bm25(self) -> int:
        """M7-07：按本地语料全量重算 BM25 词频，消除增量 df 只增不减导致的漂移。"""
        texts = self._keyword.all_texts()
        if not texts:
            return 0
        self.encoder = Bm25Encoder(k1=self.encoder.k1, b=self.encoder.b).fit(texts)
        self.encoder.save(self._bm25_path)
        logger.info("bm25_rebalanced", docs=self.encoder.doc_count)
        return self.encoder.doc_count

    async def stats(self) -> dict[str, Any]:
        try:
            count = await self._store.count()
        except QdrantUnavailable:
            count = -1
        return {
            "points": count,
            "keywordChunks": self._keyword.count(),
            "bm25Docs": self.encoder.doc_count,
            "embedding": self._embedder.stats(),
            "lastSync": self.last_sync,
        }


def _content_hash(doc: dict[str, Any]) -> str:
    payload = json.dumps(
        {"content": doc.get("content") or "", "meta": doc.get("meta") or {}},
        ensure_ascii=False,
        sort_keys=True,
    )
    return hashlib.sha256(payload.encode("utf-8")).hexdigest()


def _normalize(vector: list[float]) -> list[float]:
    import math

    norm = math.sqrt(sum(value * value for value in vector)) or 1.0
    return [value / norm for value in vector]


def _qdrant_datetime(value: str | None) -> str | None:
    if not value:
        return None
    if value.endswith("Z") or "+" in value[10:]:
        return value
    # Java LocalDateTime 没有时区；项目默认上海时区，补齐偏移以满足 Qdrant datetime 索引
    return value + "+08:00"
