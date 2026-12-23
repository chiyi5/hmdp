"""Qdrant 集合管理、写入与检索（M5-05 / M5-08）。

同一套接口支持两种运行形态：
- remote：真实 Qdrant（Docker，6333）；
- local：qdrant-client 进程内模式，用于沙箱测试与离线演示。
两者都能执行 dense+sparse 混合查询；payload 索引在 local 模式下是空操作。
"""

from __future__ import annotations

import asyncio
import time
from typing import Any

import structlog
from qdrant_client import AsyncQdrantClient, models

from ..config import Settings

logger = structlog.get_logger(__name__)


class QdrantUnavailable(Exception):
    pass


class QdrantKnowledgeStore:
    def __init__(self, settings: Settings) -> None:
        self._settings = settings
        self._client: AsyncQdrantClient | None = None
        self._lock = asyncio.Lock()
        self._cached_collection: str | None = None
        self._cached_collection_at: float = 0.0
        self._alias_cache_ttl = 30.0

    async def client(self) -> AsyncQdrantClient:
        if self._client is not None:
            return self._client
        async with self._lock:
            if self._client is None:
                if self._settings.qdrant_mode == "local":
                    self._client = AsyncQdrantClient(location=":memory:")
                else:
                    self._client = AsyncQdrantClient(
                        url=self._settings.qdrant_url,
                        timeout=int(self._settings.qdrant_timeout_seconds),
                        # 本机 Qdrant 走回环地址，不能被 HTTP(S)_PROXY 截走（否则会出现 502）
                        trust_env=False,
                    )
        return self._client

    async def aclose(self) -> None:
        if self._client is not None:
            await self._client.close()
            self._client = None

    async def health(self) -> bool:
        try:
            client = await self.client()
            await client.get_collections()
            return True
        except Exception:  # noqa: BLE001
            return False

    async def ensure_collection(self, name: str | None = None, *, recreate: bool = False) -> str:
        target = name or self._settings.qdrant_collection_base
        client = await self.client()
        try:
            if recreate and await client.collection_exists(target):
                await client.delete_collection(target)
            if not await client.collection_exists(target):
                await client.create_collection(
                    collection_name=target,
                    vectors_config={
                        "dense": models.VectorParams(
                            size=self._settings.embedding_dimensions,
                            distance=models.Distance.COSINE,
                            on_disk=False,
                        )
                    },
                    sparse_vectors_config={
                        "sparse": models.SparseVectorParams(
                            index=models.SparseIndexParams(on_disk=False)
                        )
                    },
                    hnsw_config=models.HnswConfigDiff(m=16, ef_construct=100),
                    optimizers_config=models.OptimizersConfigDiff(default_segment_number=2),
                )
            await self._create_payload_indexes(target)
            return target
        except Exception as exc:  # noqa: BLE001
            raise QdrantUnavailable(f"集合初始化失败：{exc}") from exc

    async def _create_payload_indexes(self, collection: str) -> None:
        client = await self.client()
        indexes: list[tuple[str, models.PayloadSchemaType]] = [
            ("doc_type", models.PayloadSchemaType.KEYWORD),
            ("city", models.PayloadSchemaType.KEYWORD),
            ("type_id", models.PayloadSchemaType.INTEGER),
            ("shop_id", models.PayloadSchemaType.INTEGER),
            ("avg_price", models.PayloadSchemaType.INTEGER),
            ("score", models.PayloadSchemaType.FLOAT),
            ("updated_at", models.PayloadSchemaType.DATETIME),
        ]
        for field, schema in indexes:
            try:
                await client.create_payload_index(collection, field_name=field, field_schema=schema)
            except Exception:  # noqa: BLE001 - 已存在或 local 模式不支持，均不阻塞
                continue

    async def active_collection(self) -> str:
        """优先解析别名（M7-07：30s 内存缓存避免高频 /aliases 请求）；别名不存在时回落基础集合名。"""
        now = time.monotonic()
        if (
            self._settings.qdrant_mode != "local"
            and self._cached_collection is not None
            and (now - self._cached_collection_at) < self._alias_cache_ttl
        ):
            return self._cached_collection
        alias = self._settings.qdrant_collection
        resolved = self._settings.qdrant_collection_base
        try:
            client = await self.client()
            aliases = await client.get_aliases()
            for item in aliases.aliases:
                if item.alias_name == alias:
                    resolved = item.collection_name
                    break
        except Exception:  # noqa: BLE001
            pass
        self._cached_collection = resolved
        self._cached_collection_at = now
        return resolved

    async def switch_alias(self, collection: str, alias: str | None = None) -> None:
        """原子切换别名：一次 update_collection_aliases 请求内删旧建新，并立即刷新本地缓存。"""
        target_alias = alias or self._settings.qdrant_collection
        client = await self.client()
        operations: list[Any] = []
        current = None
        try:
            aliases = await client.get_aliases()
            for item in aliases.aliases:
                if item.alias_name == target_alias:
                    current = item.collection_name
        except Exception:  # noqa: BLE001
            current = None
        if current:
            operations.append(
                models.DeleteAliasOperation(delete_alias=models.DeleteAlias(alias_name=target_alias))
            )
        operations.append(
            models.CreateAliasOperation(
                create_alias=models.CreateAlias(collection_name=collection, alias_name=target_alias)
            )
        )
        await client.update_collection_aliases(change_aliases_operations=operations)
        self._cached_collection = collection
        self._cached_collection_at = time.monotonic()

    async def upsert(self, points: list[dict[str, Any]], collection: str | None = None) -> int:
        if not points:
            return 0
        target = collection or await self.active_collection()
        client = await self.client()
        structs = [
            models.PointStruct(
                id=point["id"],
                vector={
                    "dense": point["dense"],
                    "sparse": models.SparseVector(
                        indices=point["sparse"]["indices"],
                        values=point["sparse"]["values"],
                    ),
                },
                payload=point["payload"],
            )
            for point in points
        ]
        try:
            await client.upsert(collection_name=target, points=structs, wait=True)
        except Exception as exc:  # noqa: BLE001
            raise QdrantUnavailable(f"写入向量失败：{exc}") from exc
        return len(structs)

    async def delete_source(self, doc_type: str, source_id: int, collection: str | None = None) -> None:
        target = collection or await self.active_collection()
        client = await self.client()
        selector = models.FilterSelector(
            filter=models.Filter(
                must=[
                    models.FieldCondition(key="doc_type", match=models.MatchValue(value=doc_type)),
                    models.FieldCondition(key="source_id", match=models.MatchValue(value=source_id)),
                ]
            )
        )
        try:
            await client.delete(collection_name=target, points_selector=selector, wait=True)
        except Exception as exc:  # noqa: BLE001
            raise QdrantUnavailable(f"删除向量失败：{exc}") from exc

    async def existing_hash(self, doc_type: str, source_id: int, collection: str | None = None) -> str | None:
        target = collection or await self.active_collection()
        client = await self.client()
        try:
            points, _ = await client.scroll(
                collection_name=target,
                scroll_filter=models.Filter(
                    must=[
                        models.FieldCondition(key="doc_type", match=models.MatchValue(value=doc_type)),
                        models.FieldCondition(key="source_id", match=models.MatchValue(value=source_id)),
                    ]
                ),
                limit=1,
                with_payload=["content_hash"],
            )
        except Exception as exc:  # noqa: BLE001
            raise QdrantUnavailable(f"读取索引状态失败：{exc}") from exc
        if not points:
            return None
        return (points[0].payload or {}).get("content_hash")

    async def query_hybrid(
        self,
        *,
        dense: list[float],
        sparse: dict[str, list],
        query_filter: models.Filter | None,
        dense_limit: int,
        sparse_limit: int,
        limit: int,
        collection: str | None = None,
    ) -> list[models.ScoredPoint]:
        target = collection or await self.active_collection()
        client = await self.client()
        search_params = (
            models.SearchParams(hnsw_ef=max(16, int(self._settings.qdrant_hnsw_ef)))
            if self._settings.qdrant_mode != "local"
            else None
        )
        prefetch = [
            models.Prefetch(
                query=dense,
                using="dense",
                limit=dense_limit,
                filter=query_filter,
                params=search_params,
            ),
            models.Prefetch(
                query=models.SparseVector(
                    indices=sparse["indices"],
                    values=sparse["values"],
                ),
                using="sparse",
                limit=sparse_limit,
                filter=query_filter,
            ),
        ]
        try:
            response = await client.query_points(
                collection_name=target,
                prefetch=prefetch,
                query=models.FusionQuery(fusion=models.Fusion.RRF),
                limit=limit,
                with_payload=True,
            )
            return list(response.points)
        except Exception as exc:  # noqa: BLE001
            raise QdrantUnavailable(f"混合检索失败：{exc}") from exc

    async def query_dense(
        self,
        *,
        dense: list[float],
        query_filter: models.Filter | None,
        limit: int,
        collection: str | None = None,
    ) -> list[models.ScoredPoint]:
        target = collection or await self.active_collection()
        client = await self.client()
        search_params = (
            models.SearchParams(hnsw_ef=max(16, int(self._settings.qdrant_hnsw_ef)))
            if self._settings.qdrant_mode != "local"
            else None
        )
        try:
            response = await client.query_points(
                collection_name=target,
                query=dense,
                using="dense",
                query_filter=query_filter,
                limit=limit,
                search_params=search_params,
                with_payload=True,
            )
            return list(response.points)
        except Exception as exc:  # noqa: BLE001
            raise QdrantUnavailable(f"稠密检索失败：{exc}") from exc

    async def query_sparse(
        self,
        *,
        sparse: dict[str, list],
        query_filter: models.Filter | None,
        limit: int,
        collection: str | None = None,
    ) -> list[models.ScoredPoint]:
        target = collection or await self.active_collection()
        client = await self.client()
        try:
            response = await client.query_points(
                collection_name=target,
                query=models.SparseVector(indices=sparse["indices"], values=sparse["values"]),
                using="sparse",
                query_filter=query_filter,
                limit=limit,
                with_payload=True,
            )
            return list(response.points)
        except Exception as exc:  # noqa: BLE001
            raise QdrantUnavailable(f"稀疏检索失败：{exc}") from exc

    async def count(self, collection: str | None = None) -> int:
        target = collection or await self.active_collection()
        client = await self.client()
        try:
            result = await client.count(collection_name=target, exact=True)
            return int(result.count)
        except Exception as exc:  # noqa: BLE001
            raise QdrantUnavailable(f"统计点数失败：{exc}") from exc

    async def scroll_all(
        self,
        *,
        collection: str | None = None,
        limit: int = 1000,
        with_payload: list[str] | bool = True,
    ) -> list[models.Record]:
        target = collection or await self.active_collection()
        client = await self.client()
        records: list[models.Record] = []
        offset = None
        try:
            while True:
                page, offset = await client.scroll(
                    collection_name=target,
                    limit=limit,
                    offset=offset,
                    with_payload=with_payload,
                    with_vectors=False,
                )
                records.extend(page)
                if offset is None:
                    break
            return records
        except Exception as exc:  # noqa: BLE001
            raise QdrantUnavailable(f"遍历集合失败：{exc}") from exc
