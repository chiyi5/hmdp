from __future__ import annotations

from app.rag.chunker import chunk_document


def shop_doc(content: str, source_id: int = 12) -> dict:
    return {
        "docType": "shop",
        "sourceId": source_id,
        "version": 100,
        "updatedAt": "2026-11-24T10:00:00",
        "content": content,
        "meta": {"title": "蜀香园", "city": "上海", "shop_id": source_id, "type_id": 3},
    }


def test_shop_short_document_is_single_chunk():
    chunks = chunk_document(shop_doc("店铺：蜀香园\n人均：88 元；评分：4.8"))
    assert len(chunks) == 1
    assert chunks[0].title == "蜀香园"
    assert chunks[0].metadata["shop_id"] == 12
    assert "蜀香园" in chunks[0].text


def test_shop_long_document_is_split_but_keeps_metadata():
    content = "店铺：蜀香园\n" + ("招牌菜是水煮鱼。" * 120)
    chunks = chunk_document(shop_doc(content))
    assert len(chunks) > 1
    assert all(chunk.title == "蜀香园" for chunk in chunks)
    assert all(len(chunk.text) <= 610 for chunk in chunks)
    assert "水煮鱼" in chunks[0].text


def test_blog_chunk_overlap():
    content = "探店标题：火锅记\n正文：" + ("这家店的毛肚很新鲜。" * 90)
    doc = {
        "docType": "blog",
        "sourceId": 7,
        "version": 1,
        "content": content,
        "meta": {"title": "火锅记", "shop_id": 12},
    }
    chunks = chunk_document(doc)
    assert len(chunks) >= 2
    # 相邻块存在 60 字重叠
    assert chunks[0].text[-60:] == chunks[1].text[:60]
    assert all(chunk.metadata["shop_id"] == 12 for chunk in chunks)


def test_comments_group_every_20():
    lines = [f"- {index}. 味道不错（赞 {index}）" for index in range(1, 46)]
    content = "店铺ID：12 的用户评价：\n" + "\n".join(lines)
    doc = {"docType": "comment", "sourceId": 12, "version": 1, "content": content, "meta": {}}
    chunks = chunk_document(doc)
    assert len(chunks) == 3
    assert "评价 1-20 条" in chunks[0].text
    assert "评价 21-40 条" in chunks[1].text
    assert "评价 41-45 条" in chunks[2].text
    assert all(chunk.metadata["shop_id"] == 12 for chunk in chunks)


def test_faq_is_not_split():
    doc = {
        "docType": "faq",
        "sourceId": 4,
        "version": 1,
        "content": "问题：秒杀券为什么显示排队中？\n答案：异步排队，几秒内返回结果。\n分类：seckill",
        "meta": {"title": "秒杀券为什么显示排队中？", "category": "seckill"},
    }
    chunks = chunk_document(doc)
    assert len(chunks) == 1
    assert chunks[0].title.startswith("秒杀券")
    assert chunks[0].metadata["category"] == "seckill"


def test_empty_content_returns_no_chunks():
    assert chunk_document({"docType": "shop", "sourceId": 1, "content": ""}) == []


def test_invalid_doc_type_raises():
    try:
        chunk_document({"docType": "video", "sourceId": 1, "content": "x"})
    except ValueError as exc:
        assert "docType" in str(exc)
    else:  # pragma: no cover
        raise AssertionError("应当拒绝未知 docType")
