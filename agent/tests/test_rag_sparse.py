from __future__ import annotations

from app.rag.sparse import (
    Bm25Encoder,
    encode_sparse,
    keyword_score,
    term_id,
    tokenize,
)


def test_tokenize_filters_stopwords_and_single_chinese_chars():
    tokens = tokenize("这家的水煮鱼非常好吃，推荐毛肚")
    assert "水煮鱼" in tokens
    assert "毛肚" in tokens
    assert "的" not in tokens
    assert "家" not in tokens
    # 餐饮领域核心单字词不会被单字规则误杀为空
    assert "辣" in tokenize("辣吗")
    assert tokenize("鱼和虾") == ["鱼", "虾"]


def test_term_id_is_uint32_and_stable():
    value = term_id("水煮鱼")
    assert 0 <= value < 2**32
    assert value == term_id("水煮鱼")
    assert value != term_id("毛肚")


def test_bm25_prefers_documents_with_query_terms():
    encoder = Bm25Encoder().fit(
        [
            "蜀香园招牌菜是水煮鱼，毛肚也很新鲜",
            "这家咖啡店环境安静适合办公",
            "川菜馆的辣子鸡和水煮鱼分量很足",
        ]
    )
    query = encode_sparse(encoder.encode_query("水煮鱼"))
    first = encode_sparse(encoder.encode_document("蜀香园招牌菜是水煮鱼，毛肚也很新鲜"))
    second = encode_sparse(encoder.encode_document("这家咖啡店环境安静适合办公"))
    assert query["indices"]
    assert first["indices"]
    assert second["indices"]
    # 词项存在交集
    assert set(query["indices"]) & set(first["indices"])
    assert not set(query["indices"]) & set(second["indices"])


def test_empty_document_and_stopwords_do_not_raise():
    encoder = Bm25Encoder().fit(["的 了 是"])
    assert encode_sparse(encoder.encode_document("")) == {"indices": [], "values": []}
    assert encode_sparse(encoder.encode_query("的 了")) == {"indices": [], "values": []}


def test_encoder_state_roundtrip(tmp_path):
    path = tmp_path / "bm25.json"
    encoder = Bm25Encoder().fit(["水煮鱼好吃", "毛肚新鲜"])
    encoder.save(path)
    loaded = Bm25Encoder.load(path)
    assert loaded.doc_count == encoder.doc_count
    assert loaded.idf("水煮鱼") == encoder.idf("水煮鱼")


def test_keyword_score_returns_zero_without_overlap():
    assert keyword_score(tokenize("咖啡"), "水煮鱼和毛肚") == 0.0
    assert keyword_score(tokenize("水煮鱼"), "水煮鱼和毛肚") > 0
