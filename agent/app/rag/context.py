"""上下文与引用构建（M5-10）。

规则：
- 最多 6 篇，每篇截断到约 800 token（中文按 1 字≈1 token 保守换算成字符数）；
- 编号从 [1] 开始，与 sources 事件一一对应；
- 冲突时由提示词要求优先官方店铺信息，代码层只保证来源可追溯。
"""

from __future__ import annotations

from dataclasses import dataclass
from typing import Any

_CHARS_PER_TOKEN = 1.5  # 中英混排的保守近似


@dataclass
class Citation:
    n: int
    doc_type: str
    source_id: int
    title: str
    url: str
    snippet: str
    score: float
    source: str = "qdrant"

    def to_dict(self) -> dict[str, Any]:
        return {
            "index": self.n,
            "n": self.n,
            "docType": self.doc_type,
            "sourceId": self.source_id,
            "title": self.title,
            "url": self.url,
            "snippet": self.snippet,
            "score": self.score,
            "source": self.source,
        }


def build_context(
    docs: list[dict[str, Any]],
    *,
    max_docs: int = 6,
    max_tokens_per_doc: int = 800,
) -> tuple[str, list[dict[str, Any]]]:
    """返回（给模型的编号上下文，sources 事件载荷）。"""
    max_chars = max(120, int(max_tokens_per_doc * _CHARS_PER_TOKEN))
    blocks: list[str] = []
    citations: list[Citation] = []
    for index, doc in enumerate(docs[:max_docs], start=1):
        payload = doc.get("payload") or {}
        text = str(payload.get("text") or "").strip()
        if not text:
            continue
        snippet = text[:max_chars]
        title = str(payload.get("title") or f"{payload.get('doc_type')}-{payload.get('source_id')}")
        citation = Citation(
            n=index,
            doc_type=str(payload.get("doc_type") or "unknown"),
            source_id=int(payload.get("source_id") or 0),
            title=title,
            url=source_url(payload),
            snippet=_snippet(snippet),
            score=float(doc.get("score") or 0.0),
            source=str(doc.get("source") or "qdrant"),
        )
        citations.append(citation)
        blocks.append(f"[{index}] {title}\n{snippet}")
    if not blocks:
        return "", []
    context = "检索到的资料（引用时使用方括号编号）：\n" + "\n\n".join(blocks)
    return context, [citation.to_dict() for citation in citations]


def source_url(payload: dict[str, Any]) -> str:
    doc_type = payload.get("doc_type")
    source_id = payload.get("source_id")
    if doc_type == "shop":
        return f"/shop/{source_id}"
    if doc_type == "blog":
        return f"/blog/{source_id}"
    if doc_type == "comment":
        shop_id = payload.get("shop_id") or source_id
        return f"/shop/{shop_id}#comments"
    if doc_type == "faq":
        return f"/help/faq/{source_id}"
    return "/"


def _snippet(text: str, limit: int = 120) -> str:
    single = " ".join(text.split())
    return single if len(single) <= limit else single[:limit] + "…"
