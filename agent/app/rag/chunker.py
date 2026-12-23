"""四类文档切分器（M5-03）。

切分只做“文本 → 块 + 元数据”，不关心向量化与存储，便于单测和复用。

约定：
- shop：一条店铺一个文档，正文超过 600 字才按句子切；源数据本身较短时保持单块。
- blog：按 450 字窗口、60 字重叠切分（约 300-500 token，中文按字近似）。
- comment：按 20 条评价聚合；输入正文每行一条“- …”，聚合后保留店铺与序号。
- faq：一问一答不切分。

块 ID 不在这里生成：版本号变化时 ID 必须变化，由 ingest 用
uuid5(doc_type:source_id:chunk_no:version) 统一计算。
"""

from __future__ import annotations

import re
from dataclasses import dataclass, field
from typing import Any

SHOP_MAX_CHARS = 600
BLOG_CHUNK_CHARS = 450
BLOG_OVERLAP_CHARS = 60
COMMENTS_PER_CHUNK = 20

_SENTENCE = re.compile(r"(?<=[。！？；\n])")


@dataclass
class Chunk:
    doc_type: str
    source_id: int
    chunk_no: int
    title: str
    text: str
    metadata: dict[str, Any] = field(default_factory=dict)

    def payload(self, *, version: int, content_hash: str, city: str | None) -> dict[str, Any]:
        payload: dict[str, Any] = {
            "doc_type": self.doc_type,
            "source_id": self.source_id,
            "chunk_no": self.chunk_no,
            "title": self.title,
            "text": self.text,
            "version": version,
            "content_hash": content_hash,
            "city": city,
        }
        payload.update({key: value for key, value in self.metadata.items() if value is not None})
        return payload


def chunk_document(doc: dict[str, Any], *, shop_max_chars: int = SHOP_MAX_CHARS) -> list[Chunk]:
    """把 Java 规范化文档切成块。

    doc 字段：docType / sourceId / version / updatedAt / content / meta。
    meta 可选：title、city、type_id、shop_id、avg_price、score、category。
    """
    doc_type = str(doc.get("docType") or "").lower()
    source_id = int(doc.get("sourceId") or 0)
    if source_id <= 0:
        raise ValueError("sourceId 必须为正整数")
    content = (doc.get("content") or "").strip()
    meta = dict(doc.get("meta") or {})
    title = _title(doc_type, source_id, content, meta)
    base = _base_metadata(doc_type, source_id, meta)
    if not content:
        return []

    if doc_type == "shop":
        parts = _split_long(content, shop_max_chars, overlap=0)
    elif doc_type == "blog":
        parts = _split_long(content, BLOG_CHUNK_CHARS, overlap=BLOG_OVERLAP_CHARS)
    elif doc_type == "comment":
        parts = _chunk_comments(content, source_id)
    elif doc_type == "faq":
        parts = [content]
    else:
        raise ValueError(f"不支持的 docType：{doc_type}")

    return [
        Chunk(
            doc_type=doc_type,
            source_id=source_id,
            chunk_no=index,
            title=title,
            text=part,
            metadata=dict(base),
        )
        for index, part in enumerate(parts)
        if part.strip()
    ]


def _chunk_comments(content: str, shop_id: int) -> list[str]:
    lines = [line.strip() for line in content.splitlines() if line.strip()]
    header = lines[0] if lines and not lines[0].startswith("-") else f"店铺ID：{shop_id} 的用户评价："
    comments = [line for line in lines if line.startswith("-")]
    if not comments:
        return [content]
    chunks: list[str] = []
    for start in range(0, len(comments), COMMENTS_PER_CHUNK):
        group = comments[start:start + COMMENTS_PER_CHUNK]
        chunks.append(
            f"{header}\n（评价 {start + 1}-{start + len(group)} 条）\n" + "\n".join(group)
        )
    return chunks


def _split_long(text: str, max_chars: int, overlap: int) -> list[str]:
    if len(text) <= max_chars:
        return [text]
    sentences = [part for part in _SENTENCE.split(text) if part]
    chunks: list[str] = []
    current = ""
    for sentence in sentences:
        if len(sentence) > max_chars:
            # 单句超长（无标点）：硬切
            if current:
                chunks.append(current)
                current = ""
            for start in range(0, len(sentence), max_chars - overlap):
                chunks.append(sentence[start:start + max_chars])
            continue
        if current and len(current) + len(sentence) > max_chars:
            chunks.append(current)
            current = current[-overlap:] if overlap else ""
        current += sentence
    if current.strip():
        chunks.append(current)
    return chunks


def _title(doc_type: str, source_id: int, content: str, meta: dict[str, Any]) -> str:
    if meta.get("title"):
        return str(meta["title"])
    first_line = content.splitlines()[0] if content else ""
    for prefix in ("店铺：", "探店标题：", "问题："):
        if first_line.startswith(prefix):
            return first_line[len(prefix):].strip()
    return f"{doc_type}-{source_id}"


def _base_metadata(doc_type: str, source_id: int, meta: dict[str, Any]) -> dict[str, Any]:
    metadata = {
        "shop_id": meta.get("shop_id"),
        "type_id": meta.get("type_id"),
        "avg_price": meta.get("avg_price"),
        "score": meta.get("score"),
        "category": meta.get("category"),
        "updated_at": meta.get("updated_at"),
    }
    if metadata["shop_id"] is None and doc_type == "comment":
        metadata["shop_id"] = source_id
    return metadata
