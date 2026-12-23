"""稀疏向量：jieba 分词 + BM25（M5-06）。

设计取舍：
- 词项用 4 字节 BLAKE2b 哈希到 uint32，Qdrant sparse vector 只接受整数下标；
- IDF 留在文档侧权重里，查询侧只放词频，这样 Qdrant 的点积近似 BM25；
- 编码器状态（df/N/avgdl）可持久化，增量索引时继续观察新文档，全量重建时重置。
"""

from __future__ import annotations

import hashlib
import json
import math
import re
import threading
from collections import Counter
from collections.abc import Iterable
from functools import lru_cache
from pathlib import Path

import jieba

_TOKEN = re.compile(r"[一-鿿]+|[a-zA-Z][a-zA-Z0-9_]+|\d+(?:\.\d+)?")
_STOPWORDS = set(
    """
    的 了 是 在 和 与 及 或 有 也 就 都 而 及其 以及 一个 一些 这个 那个 这些 那些
    我 你 他 她 它 我们 你们 他们 这 那 什么 怎么 如何 为什么 可以 能 会 要
    吗 呢 吧 啊 呀 哦 嗯 的话 因为 所以 但是 不过 如果 然后 还是 就是 比较 非常
    很 最 更 已经 正在 进行 相关 介绍 推荐 一家 哪些 哪个 多少
    a an the and or of to in on for with is are was were be been this that these those
    """.split()
)
_HASH_SIZE = 1 << 32
# 本地生活与餐饮领域核心单字词白名单：避免“想吃面”“有鱼吗”“微辣”被单字过滤误杀为空查询
_DOMAIN_SINGLE_CHARS = frozenset(
    "面粉粥饭饼包饺肉鱼虾蟹牛羊鸡鸭鹅猪蛙贝蚝辣麻甜酸苦咸鲜清淡香脆嫩茶酒啤咖冰奶汤锅串烤炸蒸卤焖炖炒涮斋素菜蔬果糕糖券卡"
)


@lru_cache(maxsize=4096)
def _tokenize_cached(text: str) -> tuple[str, ...]:
    tokens: list[str] = []
    for raw in jieba.lcut(text.lower()):
        for piece in _TOKEN.findall(raw):
            piece = piece.strip()
            if not piece or piece in _STOPWORDS:
                continue
            if len(piece) == 1 and not piece.isascii() and piece not in _DOMAIN_SINGLE_CHARS:
                continue
            if len(piece) > 24:
                continue
            tokens.append(piece)
    return tuple(tokens)


def tokenize(text: str) -> list[str]:
    """中文走 jieba，英文/数字保留；过滤停用词与单字噪声（M7-07：LRU 缓存热查询分词结果）。"""
    if not text:
        return []
    return list(_tokenize_cached(text))


def term_id(term: str) -> int:
    digest = hashlib.blake2b(term.encode("utf-8"), digest_size=4).digest()
    return int.from_bytes(digest, "big") % _HASH_SIZE


def encode_sparse(weights: dict[int, float]) -> dict[str, list]:
    """Qdrant SparseVector 的 JSON 形式；空向量返回空下标。"""
    items = sorted((index, value) for index, value in weights.items() if value > 0)
    return {
        "indices": [index for index, _ in items],
        "values": [round(value, 6) for _, value in items],
    }


class Bm25Encoder:
    def __init__(self, k1: float = 1.2, b: float = 0.75) -> None:
        self.k1 = k1
        self.b = b
        self.doc_count = 0
        self.total_length = 0
        self.doc_freq: Counter[str] = Counter()
        self.observed_since_fit = 0
        self._lock = threading.Lock()

    @property
    def avg_length(self) -> float:
        return self.total_length / self.doc_count if self.doc_count else 1.0

    def fit(self, texts: Iterable[str]) -> Bm25Encoder:
        with self._lock:
            self.doc_count = 0
            self.total_length = 0
            self.doc_freq.clear()
            self.observed_since_fit = 0
        for text in texts:
            self.observe(text, count_drift=False)
        return self

    def observe(self, text: str, *, count_drift: bool = True) -> None:
        tokens = tokenize(text)
        if not tokens:
            return
        with self._lock:
            self.doc_count += 1
            self.total_length += len(tokens)
            for term in set(tokens):
                self.doc_freq[term] += 1
            if count_drift:
                self.observed_since_fit += 1

    def needs_rebalance(self, threshold: int) -> bool:
        return threshold > 0 and self.observed_since_fit >= threshold

    def idf(self, term: str) -> float:
        n = max(self.doc_count, 1)
        df = self.doc_freq.get(term, 0)
        return math.log(1 + (n - df + 0.5) / (df + 0.5))

    def encode_document(self, text: str) -> dict[int, float]:
        tokens = tokenize(text)
        if not tokens:
            return {}
        counts = Counter(tokens)
        length = len(tokens)
        avg = self.avg_length or 1.0
        weights: dict[int, float] = {}
        for term, tf in counts.items():
            inverse = self.idf(term)
            norm = tf * (self.k1 + 1) / (tf + self.k1 * (1 - self.b + self.b * length / avg))
            index = term_id(term)
            weights[index] = weights.get(index, 0.0) + inverse * norm
        return weights

    def encode_query(self, text: str) -> dict[int, float]:
        tokens = tokenize(text)
        if not tokens:
            return {}
        weights: dict[int, float] = {}
        for term, tf in Counter(tokens).items():
            index = term_id(term)
            weights[index] = weights.get(index, 0.0) + float(tf)
        return weights

    def to_dict(self) -> dict:
        return {
            "k1": self.k1,
            "b": self.b,
            "docCount": self.doc_count,
            "totalLength": self.total_length,
            "docFreq": dict(self.doc_freq),
        }

    @classmethod
    def from_dict(cls, data: dict) -> Bm25Encoder:
        encoder = cls(k1=float(data.get("k1", 1.2)), b=float(data.get("b", 0.75)))
        encoder.doc_count = int(data.get("docCount", 0))
        encoder.total_length = int(data.get("totalLength", 0))
        encoder.doc_freq = Counter(data.get("docFreq") or {})
        return encoder

    def save(self, path: str | Path) -> None:
        target = Path(path)
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(json.dumps(self.to_dict(), ensure_ascii=False), encoding="utf-8")

    @classmethod
    def load(cls, path: str | Path) -> Bm25Encoder:
        source = Path(path)
        if not source.exists():
            return cls()
        try:
            return cls.from_dict(json.loads(source.read_text(encoding="utf-8")))
        except (json.JSONDecodeError, ValueError):
            return cls()


def keyword_score(query_tokens: list[str], text: str) -> float:
    """关键词回落的轻量打分：查询词覆盖率 + 命中次数，避免依赖 Qdrant。"""
    if not query_tokens:
        return 0.0
    tokens = tokenize(text)
    if not tokens:
        return 0.0
    token_set = set(tokens)
    hit = sum(1 for term in query_tokens if term in token_set)
    if hit == 0:
        return 0.0
    return hit / len(set(query_tokens)) + 0.05 * min(len(tokens), 100) / 100
