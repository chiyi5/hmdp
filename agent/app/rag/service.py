"""RAG 服务装配：把 embedding、Qdrant、索引、检索、重排组成一个可注入对象。"""

from __future__ import annotations

from typing import Any

import structlog

from ..clients.embedding import create_embedding_provider
from ..clients.java_client import JavaToolClient
from ..clients.qdrant import QdrantKnowledgeStore
from ..config import Settings
from .context import build_context
from .ingest import RagIndexer
from .keyword_index import KeywordIndex
from .rerank import create_reranker
from .retriever import RagRetriever

logger = structlog.get_logger(__name__)


class RagService:
    def __init__(self, settings: Settings, java_client: JavaToolClient) -> None:
        self._settings = settings
        self.store = QdrantKnowledgeStore(settings)
        self.embedder = create_embedding_provider(settings)
        self.reranker = create_reranker(settings)
        self.keyword_index = KeywordIndex(settings.rag_keyword_fallback_path)
        self.indexer = RagIndexer(
            settings, self.store, self.embedder, self.keyword_index, java_client
        )
        self.retriever = RagRetriever(
            settings,
            self.store,
            self.embedder,
            self.reranker,
            self.keyword_index,
            self.indexer.encoder,
        )
        self.started = False

    async def start(self) -> None:
        if not self._settings.rag_enabled:
            return
        await self.indexer.initialize()
        self.started = True

    async def retrieve_for_chat(
        self,
        question: str,
        slots: dict[str, Any] | None = None,
    ) -> tuple[list[dict[str, Any]], str, list[dict[str, Any]]]:
        filters = {
            "shop_id": (slots or {}).get("shop_id"),
            "type_id": (slots or {}).get("type_id"),
            "max_avg_price": (slots or {}).get("max_avg_price"),
        }
        docs = await self.retriever.retrieve(question, filters=filters)
        context, sources = build_context(
            docs,
            max_docs=self._settings.rag_top_k,
            max_tokens_per_doc=self._settings.rag_context_doc_max_tokens,
        )
        return docs, context, sources

    async def sync(
        self,
        doc_type: str,
        source_id: int,
        op: str,
        token: str,
        *,
        trace_id: str = "",
    ) -> dict[str, Any]:
        result = await self.indexer.sync(doc_type, source_id, op, token, trace_id=trace_id)
        self.retriever.use_encoder(self.indexer.encoder)
        return result

    async def rebuild(self, token: str, *, trace_id: str = "") -> dict[str, Any]:
        result = await self.indexer.rebuild(token, trace_id=trace_id)
        self.retriever.use_encoder(self.indexer.encoder)
        return result

    async def stats(self) -> dict[str, Any]:
        data = await self.indexer.stats()
        data.update(
            {
                "enabled": self._settings.rag_enabled,
                "started": self.started,
                "qdrantMode": self._settings.qdrant_mode,
                "retrieval": self.retriever.stats(),
            }
        )
        return data

    async def aclose(self) -> None:
        await self.embedder.aclose()
        await self.reranker.aclose()
        await self.store.aclose()
