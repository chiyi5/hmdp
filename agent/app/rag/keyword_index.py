"""关键词回落索引（Gate G5）。

Qdrant 不可用时不能让知识问答直接报错。索引过程把每个块的文本与元数据同步写入本地 JSON，
检索侧用 jieba 分词覆盖率打分；它不追求语义效果，只保证“有依据、能溯源、可继续服务”。
"""

from __future__ import annotations

import json
import threading
from pathlib import Path
from typing import Any

from .sparse import keyword_score, tokenize


class KeywordIndex:
    def __init__(self, path: str) -> None:
        self._path = Path(path)
        self._lock = threading.Lock()
        self._chunks: dict[str, dict[str, Any]] = {}
        self._load()

    def _load(self) -> None:
        if not self._path.exists():
            return
        try:
            raw = json.loads(self._path.read_text(encoding="utf-8"))
            for chunk in raw.get("chunks") or []:
                if isinstance(chunk, dict) and chunk.get("id"):
                    self._chunks[str(chunk["id"])] = chunk
        except (json.JSONDecodeError, OSError):
            self._chunks = {}

    def _persist(self) -> None:
        try:
            self._path.parent.mkdir(parents=True, exist_ok=True)
            tmp = self._path.with_suffix(".tmp")
            tmp.write_text(
                json.dumps({"chunks": list(self._chunks.values())}, ensure_ascii=False),
                encoding="utf-8",
            )
            tmp.replace(self._path)
        except OSError:
            pass

    def replace_document(self, doc_type: str, source_id: int, chunks: list[dict[str, Any]]) -> None:
        with self._lock:
            for key, chunk in list(self._chunks.items()):
                if chunk.get("doc_type") == doc_type and int(chunk.get("source_id") or 0) == source_id:
                    self._chunks.pop(key, None)
            for chunk in chunks:
                self._chunks[str(chunk["id"])] = chunk
            self._persist()

    def remove_document(self, doc_type: str, source_id: int) -> None:
        self.replace_document(doc_type, source_id, [])

    def replace_all(self, chunks: list[dict[str, Any]]) -> None:
        """全量重建用：一次替换全部块，只落盘一次。"""
        with self._lock:
            self._chunks = {
                str(chunk["id"]): chunk for chunk in chunks if chunk.get("id")
            }
            self._persist()

    def reset(self) -> None:
        with self._lock:
            self._chunks = {}
            self._persist()

    def count(self) -> int:
        return len(self._chunks)

    def all_texts(self) -> list[str]:
        """返回所有缓存块文本，用于 BM25 定期重算以消除增量 IDF 漂移（M7-07）。"""
        with self._lock:
            return [str(chunk.get("text") or "") for chunk in self._chunks.values() if chunk.get("text")]

    def search(
        self,
        query: str,
        *,
        limit: int,
        doc_types: list[str] | None = None,
        shop_id: int | None = None,
        max_avg_price: int | None = None,
        city: str | None = None,
    ) -> list[dict[str, Any]]:
        query_terms = tokenize(query)
        scored: list[tuple[float, dict[str, Any]]] = []
        with self._lock:
            candidates = list(self._chunks.values())
        for chunk in candidates:
            if doc_types and chunk.get("doc_type") not in doc_types:
                continue
            if shop_id is not None and int(chunk.get("shop_id") or 0) != shop_id:
                continue
            if max_avg_price is not None and chunk.get("avg_price") is not None:
                if int(chunk["avg_price"]) > max_avg_price:
                    continue
            if city and chunk.get("city") and chunk.get("city") != city:
                continue
            score = keyword_score(query_terms, str(chunk.get("text") or ""))
            if score <= 0:
                continue
            scored.append((score, chunk))
        scored.sort(key=lambda item: (-item[0], str(item[1].get("id"))))
        results = []
        for score, chunk in scored[:limit]:
            results.append(
                {
                    "id": chunk.get("id"),
                    "score": round(score, 6),
                    "payload": chunk,
                    "source": "keyword-fallback",
                }
            )
        return results
