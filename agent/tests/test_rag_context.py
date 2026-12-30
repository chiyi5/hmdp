from __future__ import annotations

from app.rag.context import build_context, source_url


def doc(doc_type: str, source_id: int, text: str, score: float = 0.5, **payload) -> dict:
    return {
        "id": f"{doc_type}-{source_id}",
        "score": score,
        "source": "qdrant",
        "payload": {
            "doc_type": doc_type,
            "source_id": source_id,
            "title": payload.pop("title", f"{doc_type} {source_id}"),
            "text": text,
            **payload,
        },
    }


def test_context_numbers_documents_and_sources_one_to_one():
    context, sources = build_context(
        [
            doc("shop", 12, "蜀香园招牌菜是水煮鱼。", title="蜀香园"),
            doc("comment", 12, "毛肚很新鲜。", title="评价"),
        ]
    )
    assert "[1] 蜀香园" in context
    assert "[2] 评价" in context
    assert [item["n"] for item in sources] == [1, 2]
    assert [item["index"] for item in sources] == [1, 2]
    assert sources[0]["url"] == "/shop/12"
    assert sources[1]["url"] == "/shop/12#comments"
    assert sources[0]["snippet"].startswith("蜀香园")


def test_context_truncates_long_documents():
    context, sources = build_context([doc("blog", 7, "长" * 5000)], max_tokens_per_doc=100)
    assert len(sources[0]["snippet"]) == 121  # 120 + 省略号
    assert len(context) < 1500


def test_context_empty_when_no_docs():
    assert build_context([]) == ("", [])


def test_source_urls():
    assert source_url({"doc_type": "faq", "source_id": 4}) == "/help/faq/4"
    assert source_url({"doc_type": "blog", "source_id": 7}) == "/blog/7"
    assert source_url({"doc_type": "unknown", "source_id": 1}) == "/"
