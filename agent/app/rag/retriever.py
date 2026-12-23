"""混合检索与重排（M5-08 / M5-09）。

流程：过滤条件校验 → dense Top40 + sparse Top40 → RRF Top20 → 重排 Top6。
Qdrant 不可用或超时 → 本地关键词索引兜底，明确标记 source=keyword-fallback。
错误的过滤条件只丢弃该条件，不追求“严格过滤到 0 条”。
"""

from __future__ import annotations

import asyncio
import time
from typing import Any

import structlog
from qdrant_client import models

from ..clients.embedding import EmbeddingProvider
from ..clients.qdrant import QdrantKnowledgeStore
from ..config import Settings
from ..observability.metrics import get_metrics
from .keyword_index import KeywordIndex
from .rerank import RerankProvider
from .sparse import Bm25Encoder, encode_sparse, keyword_score, tokenize

logger = structlog.get_logger(__name__)


class RagRetriever:
    def __init__(
        self,
        settings: Settings,
        store: QdrantKnowledgeStore,
        embedder: EmbeddingProvider,
        reranker: RerankProvider,
        keyword_index: KeywordIndex,
        encoder: Bm25Encoder,
    ) -> None:
        self._settings = settings
        self._store = store
        self._embedder = embedder
        self._reranker = reranker
        self._keyword = keyword_index
        self._encoder = encoder
        self.last_mode = "unknown"
        self.rerank_fallbacks = 0
        self.last_rerank_error = ""
        self.last_rerank_ms = 0.0

    @property
    def min_relevance(self) -> float:
        configured = self._settings.rag_min_relevance
        default_min = float(getattr(self._reranker, "min_relevance", 0.05))
        return default_min if configured is None else configured

    def use_encoder(self, encoder: Bm25Encoder) -> None:
        """全量重建会替换 BM25 状态，检索器必须同步。"""
        self._encoder = encoder

    async def retrieve(
        self,
        query: str,
        *,
        filters: dict[str, Any] | None = None,
        top_k: int | None = None,
    ) -> list[dict[str, Any]]:
        if not self._settings.rag_enabled or not query.strip():
            self.last_mode = "disabled"
            return []
        limit = top_k or self._settings.rag_top_k
        query_filter, normalized = self.build_filter(filters or {})
        started = time.perf_counter()
        try:
            dense = (await self._embedder.embed([query], text_type="query"))[0]
            sparse = encode_sparse(self._encoder.encode_query(query))
            fused = await self._store.query_hybrid(
                dense=dense,
                sparse=sparse,
                query_filter=query_filter,
                dense_limit=self._settings.rag_dense_limit,
                sparse_limit=self._settings.rag_sparse_limit,
                limit=self._settings.rag_fusion_limit,
            )
            docs = [
                {
                    "id": str(point.id),
                    "score": float(point.score or 0.0),
                    "payload": dict(point.payload or {}),
                    "source": "qdrant",
                }
                for point in fused
            ]
            if not docs:
                self.last_mode = "qdrant-empty"
                get_metrics().record_rag("qdrant-empty", (time.perf_counter() - started) * 1000)
                return []
            reranked = await self._rerank(query, docs, limit, normalized)
            self.last_mode = "hybrid"
            get_metrics().record_rag("hybrid", (time.perf_counter() - started) * 1000)
            return reranked
        except Exception as exc:  # noqa: BLE001 - 任何检索故障都走回落
            if isinstance(exc, asyncio.CancelledError | KeyboardInterrupt):
                raise
            logger.warning("rag_qdrant_fallback", error=exc.__class__.__name__, detail=str(exc)[:200])
            self.last_mode = "keyword-fallback"
            get_metrics().record_rag(
                "keyword-fallback",
                (time.perf_counter() - started) * 1000,
                qdrant_failed=True,
            )
            results = self._keyword.search(
                query,
                limit=self._settings.rag_fusion_limit,
                doc_types=normalized.get("doc_types"),
                shop_id=normalized.get("shop_id"),
                max_avg_price=normalized.get("max_avg_price"),
                city=normalized.get("city"),
            )
            return results[:limit]

    async def _rerank(
        self,
        query: str,
        docs: list[dict[str, Any]],
        limit: int,
        normalized: dict[str, Any],
    ) -> list[dict[str, Any]]:
        texts = [str((doc.get("payload") or {}).get("text") or "") for doc in docs]
        started = time.perf_counter()
        try:
            ranked = await asyncio.wait_for(
                self._reranker.rerank(query, texts, limit),
                timeout=self._settings.rerank_timeout_ms / 1000,
            )
        except Exception as exc:  # noqa: BLE001 - 超时/失败都回退 RRF 顺序并执行兜底相关度过滤
            # 在降级处统计：外层超时会直接取消请求，重排客户端自己记不到
            self.rerank_fallbacks += 1
            self.last_rerank_error = str(exc)[:200] or exc.__class__.__name__
            logger.warning("rag_rerank_fallback", error=exc.__class__.__name__)
            return self._filter_rrf_fallback(query, docs, limit)
        finally:
            self.last_rerank_ms = (time.perf_counter() - started) * 1000
        output: list[dict[str, Any]] = []
        for index, score in ranked:
            if index < 0 or index >= len(docs):
                continue
            doc = dict(docs[index])
            doc["rrfScore"] = doc.get("score")
            doc["score"] = float(score)
            output.append(doc)
        if not output:
            return self._filter_rrf_fallback(query, docs, limit)
        # 重排分数过低视为“没有依据”：宁可回答没查到，也不拿弱相关文档硬答。
        relevant = [doc for doc in output if float(doc.get("score") or 0.0) >= self.min_relevance]
        return relevant

    def _filter_rrf_fallback(
        self, query: str, docs: list[dict[str, Any]], limit: int
    ) -> list[dict[str, Any]]:
        """重排超时/异常回退时的双量纲拒答防线：要求命中词面重合或双路 RRF（>0.5，排除单路稠密近邻硬凑）。"""
        if self.min_relevance <= 0:
            return docs[:limit]
        q_tokens = tokenize(query)
        filtered: list[dict[str, Any]] = []
        for doc in docs:
            text = str((doc.get("payload") or {}).get("text") or "")
            text_lower = text.lower()
            rrf_score = float(doc.get("score") or 0.0)
            lexical_hit = bool(q_tokens) and (
                keyword_score(q_tokens, text) > 0 or any(term in text_lower for term in q_tokens)
            )
            if rrf_score > 0.5 or lexical_hit:
                filtered.append(doc)
            if len(filtered) >= limit:
                break
        return filtered

    def build_filter(self, filters: dict[str, Any]) -> tuple[models.Filter | None, dict[str, Any]]:
        """校验并构造过滤条件；非法值丢弃并记录，绝不因过滤让结果变 0。"""
        must: list[models.Condition] = []
        normalized: dict[str, Any] = {}
        doc_types = filters.get("doc_types")
        if isinstance(doc_types, str):
            doc_types = [doc_types]
        if isinstance(doc_types, list):
            valid_types = [item for item in doc_types if item in {"shop", "blog", "comment", "faq"}]
            if valid_types:
                normalized["doc_types"] = valid_types
                must.append(
                    models.FieldCondition(key="doc_type", match=models.MatchAny(any=valid_types))
                )
        city = filters.get("city")
        if isinstance(city, str) and 0 < len(city.strip()) <= 20:
            normalized["city"] = city.strip()
            must.append(
                models.FieldCondition(key="city", match=models.MatchValue(value=city.strip()))
            )
        type_id = filters.get("type_id")
        if _positive_int(type_id):
            normalized["type_id"] = int(type_id)
            must.append(
                models.FieldCondition(key="type_id", match=models.MatchValue(value=int(type_id)))
            )
        shop_id = filters.get("shop_id")
        if _positive_int(shop_id):
            normalized["shop_id"] = int(shop_id)
            must.append(
                models.FieldCondition(key="shop_id", match=models.MatchValue(value=int(shop_id)))
            )
        max_price = filters.get("max_avg_price")
        if _positive_int(max_price):
            normalized["max_avg_price"] = int(max_price)
            must.append(
                models.FieldCondition(key="avg_price", range=models.Range(lte=float(max_price)))
            )
        return (models.Filter(must=must) if must else None), normalized

    def stats(self) -> dict[str, Any]:
        return {
            "mode": self.last_mode,
            "embedding": self._embedder.stats(),
            "rerank": self._reranker.stats(),
            "rerankFallbacks": self.rerank_fallbacks,
            "lastRerankError": self.last_rerank_error,
            "keywordChunks": self._keyword.count(),
            "bm25Docs": self._encoder.doc_count,
        }


def _positive_int(value: Any) -> bool:
    if value is None or isinstance(value, bool):
        return False
    try:
        return int(value) > 0
    except (TypeError, ValueError):
        return False
