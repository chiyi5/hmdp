"""M5-13 RAG 评测脚本：Recall@5（命中任意一篇即算）、覆盖率@5（应命中篇数的比例）、
MRR、nDCG@10、引用准确率、检索 P95。

默认使用仓库内合成语料 + 本地 Qdrant 进程内模式 + 确定性 embedding，
保证没有 Docker/API Key 也能复现整条链路；在真机上通过环境变量切换：

    EMBEDDING_MODE=real DASHSCOPE_API_KEY=... QDRANT_MODE=remote \
        python scripts/eval_rag.py --output ../../docs/evidence/m5-eval-real.json

评测问题 60 条（五类各 12 条）；超出范围的问题不计入 Recall，单独统计“拒答率”。
"""

from __future__ import annotations

import argparse
import asyncio
import hashlib
import json
import math
import statistics
import sys
import time
from collections import Counter
from datetime import UTC, datetime
from pathlib import Path
from typing import Any

ROOT = Path(__file__).resolve().parent.parent
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from app.config import Settings  # noqa: E402
from app.domain import ToolResult  # noqa: E402
from app.rag.context import build_context  # noqa: E402
from app.rag.rerank import create_reranker  # noqa: E402
from app.rag.service import RagService  # noqa: E402

DOC_TYPES = ("shop", "blog", "comment", "faq")
# 不该检索出内容的两类题：与本地生活无关；相关但资料里没有答案
NO_ANSWER = {"out_of_scope", "unanswerable"}


class CorpusJavaClient:
    """只实现 M5-02 的取数接口；评测不依赖真实 Java/MySQL。"""

    def __init__(self, corpus: list[dict]) -> None:
        self.corpus = corpus

    async def list_rag_docs(
        self, token, doc_type, *, updated_after=None, page=1, size=100, trace_id=""
    ) -> ToolResult:
        items = [doc for doc in self.corpus if doc.get("docType") == doc_type]
        start = (page - 1) * size
        batch = items[start:start + size]
        return ToolResult(
            tool="list_rag_docs",
            ok=True,
            data={
                "items": batch,
                "page": page,
                "size": size,
                "total": len(items),
                "hasMore": start + len(batch) < len(items),
            },
        )

    async def get_rag_doc(self, token, doc_type, source_id, *, trace_id="") -> ToolResult:
        for doc in self.corpus:
            if doc.get("docType") == doc_type and int(doc.get("sourceId")) == source_id:
                return ToolResult(tool="get_rag_doc", ok=True, data=doc)
        return ToolResult(tool="get_rag_doc", ok=False, code="NOT_FOUND", message="不存在")

    async def report_rag_status(self, token, items, *, trace_id="") -> ToolResult:
        return ToolResult(tool="report_rag_status", ok=True, data={"changed": len(items)})


def percentile(values: list[float], ratio: float) -> float:
    if not values:
        return 0.0
    ordered = sorted(values)
    index = min(len(ordered) - 1, max(0, math.ceil(ratio * len(ordered)) - 1))
    return ordered[index]


def dcg(relevances: list[int]) -> float:
    return sum(rel / math.log2(index + 2) for index, rel in enumerate(relevances))


def evaluate_question(question: dict, docs: list[dict], context_sources: list[dict]) -> dict:
    expected = {(item["docType"], int(item["sourceId"])) for item in question.get("expected") or []}
    ranked = [
        (str(doc["payload"].get("doc_type")), int(doc["payload"].get("source_id")))
        for doc in docs
    ]
    if not expected:
        return {
            "id": question["id"],
            "category": question["category"],
            "refused": len(docs) == 0,
            "retrieved": len(docs),
        }
    hit_ranks = [index + 1 for index, item in enumerate(ranked) if item in expected]
    first_rank = hit_ranks[0] if hit_ranks else None
    relevance = [1 if item in expected else 0 for item in ranked]
    ideal = sorted(relevance, reverse=True)
    ideal_dcg = dcg(ideal)
    ndcg = dcg(relevance) / ideal_dcg if ideal_dcg > 0 else 0.0
    cited = {(item["docType"], int(item["sourceId"])) for item in context_sources}
    citation_hit = bool(expected & cited)
    mapping_ok = all(
        item["n"] == index + 1 and item.get("url")
        for index, item in enumerate(context_sources)
    )
    return {
        "id": question["id"],
        "category": question["category"],
        "recall_at_5": bool(set(hit_ranks) & {1, 2, 3, 4, 5}),
        "coverage_at_5": len(expected & set(ranked[:5])) / len(expected),
        "mrr": 1.0 / first_rank if first_rank else 0.0,
        "ndcg_at_10": round(ndcg, 6),
        "citation_hit": citation_hit,
        "citation_mapping_ok": mapping_ok,
        "retrieved": len(docs),
        "first_rank": first_rank,
    }


async def run(args: argparse.Namespace) -> dict:
    corpus_path = Path(args.corpus)
    golden_path = Path(args.golden)
    corpus = json.loads(corpus_path.read_text(encoding="utf-8"))
    golden = [
        json.loads(line)
        for line in golden_path.read_text(encoding="utf-8").splitlines()
        if line.strip()
    ]
    if len(golden) != 60:
        raise SystemExit(f"黄金问题应为 60 条，实际 {len(golden)}")
    unanswerable = [
        json.loads(line)
        for line in (golden_path.parent / "golden_rag_unanswerable.jsonl").read_text("utf-8").splitlines()
        if line.strip()
    ]

    # 每次运行用独立子目录，避免复用上一轮的 BM25 状态与缓存
    workdir = Path(args.workdir) / datetime.now().strftime("%Y%m%d-%H%M%S-%f")
    workdir.mkdir(parents=True, exist_ok=True)

    overrides: dict[str, Any] = {
        "llm_mode": "mock",
        "agent_internal_token": "eval-token",
        "rag_enabled": True,
        "embedding_cache_dir": str(workdir / "cache"),
        "rag_keyword_fallback_path": str(workdir / "keyword.json"),
        "qdrant_mode": args.qdrant_mode,
        "qdrant_collection_base": "hmdp_eval_v3_1024",
        "qdrant_collection": "hmdp_eval_current",
        "rag_top_k": 6,
        "rerank_timeout_ms": args.rerank_timeout_ms,
    }
    # 先取回未过滤的结果，再按门槛过滤：一次调用就能对比不同门槛
    online = Settings(llm_mode="mock")
    configured = online.rag_min_relevance if args.min_relevance is None else args.min_relevance
    overrides["rag_min_relevance"] = 0.0
    if args.embedding_mode:
        overrides["embedding_mode"] = args.embedding_mode
    if args.rerank_mode:
        overrides["rerank_mode"] = args.rerank_mode
    settings = Settings(**overrides)
    threshold = create_reranker(settings).min_relevance if configured is None else configured

    java = CorpusJavaClient(corpus)
    service = RagService(settings, java)  # type: ignore[arg-type]
    await service.start()
    rebuild = await service.rebuild("eval-token")

    retrieved: list[tuple[dict, list[dict]]] = []
    latencies: list[float] = []
    rerank_ms: list[float] = []
    modes: Counter[str] = Counter()
    for question in golden + unanswerable:
        started = time.perf_counter()
        docs = await service.retriever.retrieve(question["question"], top_k=10)
        latencies.append((time.perf_counter() - started) * 1000)
        rerank_ms.append(service.retriever.last_rerank_ms)
        modes[service.retriever.last_mode] += 1
        retrieved.append((question, docs))
    results = _evaluate(retrieved, threshold, settings.rag_top_k)

    # 必须在提问之后统计，否则看不到检索阶段的失败和降级
    stats = await service.stats()

    # 重排降级的题没有真实相关度分数（只有融合排名分），不能参与门槛标定
    scored = [(question, docs) for question, docs in retrieved if all("rrfScore" in doc for doc in docs)]
    in_scope = [item for item in results if item["category"] not in NO_ANSWER]
    out_scope = [item for item in results if item["category"] == "out_of_scope"]
    metrics = {
        "questions": len(results),
        "minRelevance": threshold,
        "inScope": len(in_scope),
        "recallAt5": round(sum(item["recall_at_5"] for item in in_scope) / len(in_scope), 4),
        "coverageAt5": round(statistics.fmean(item["coverage_at_5"] for item in in_scope), 4),
        "mrr": round(statistics.fmean(item["mrr"] for item in in_scope), 4),
        "ndcgAt10": round(statistics.fmean(item["ndcg_at_10"] for item in in_scope), 4),
        "citationAccuracy": round(
            sum(item["citation_hit"] for item in in_scope) / len(in_scope), 4
        ),
        "citationMappingOk": all(item["citation_mapping_ok"] for item in in_scope),
        "retrievalP50Ms": round(percentile(latencies, 0.5), 2),
        "retrievalP95Ms": round(percentile(latencies, 0.95), 2),
        "rerankOverOnlineTimeout": sum(ms > online.rerank_timeout_ms for ms in rerank_ms),
        "onlineRerankTimeoutMs": online.rerank_timeout_ms,
        "outOfScopeRefusalRate": round(
            sum(item["refused"] for item in out_scope) / max(1, len(out_scope)), 4
        ),
        "unanswerableRefusalRate": _refusal_rate(results, "unanswerable"),
        "thresholdSweep": _sweep(scored, settings.rag_top_k),
        "scoreRange": _score_range(scored),
        "scoredQuestions": len(scored),
        "rebuild": rebuild,
        "retrievalModes": dict(modes),
        "rerankFallbacks": stats.get("retrieval", {}).get("rerankFallbacks", 0),
        "lastRerankError": stats.get("retrieval", {}).get("lastRerankError", ""),
    }
    thresholds = {
        "recallAt5": 0.80,
        "citationAccuracy": 0.95,
        "retrievalP95Ms": 300.0,
    }
    passed = (
        metrics["recallAt5"] >= thresholds["recallAt5"]
        and metrics["citationAccuracy"] >= thresholds["citationAccuracy"]
        and metrics["retrievalP95Ms"] < thresholds["retrievalP95Ms"]
        and metrics["citationMappingOk"]
    )

    report = {
        "generatedAt": datetime.now(UTC).isoformat(),
        "config": {
            "corpus": str(corpus_path),
            "golden": str(golden_path),
            "corpusSha256": hashlib.sha256(corpus_path.read_bytes()).hexdigest(),
            "goldenSha256": hashlib.sha256(golden_path.read_bytes()).hexdigest(),
            "embedding": stats.get("embedding"),
            "rerank": stats.get("retrieval", {}).get("rerank"),
            "qdrantMode": settings.qdrant_mode,
            "collection": rebuild.get("collection"),
        },
        "metrics": metrics,
        "thresholds": thresholds,
        "passed": passed,
        "byCategory": _by_category(in_scope),
        "details": results,
    }

    await service.aclose()
    return report


def _evaluate(retrieved: list[tuple[dict, list[dict]]], threshold: float, top_k: int) -> list[dict]:
    results = []
    for question, docs in retrieved:
        # 与 RagRetriever._rerank 一致：只有真正重排过的结果才按门槛过滤
        kept = [doc for doc in docs if "rrfScore" not in doc or float(doc["score"]) >= threshold]
        _context, sources = build_context(kept[:top_k])
        item = evaluate_question(question, kept, sources)
        item["reranked"] = all("rrfScore" in doc for doc in docs)
        item["topScores"] = [round(float(doc["score"]), 4) for doc in docs[:3]]
        results.append(item)
    return results


def _refusal_rate(results: list[dict], category: str) -> float:
    group = [item for item in results if item["category"] == category]
    return round(sum(item["refused"] for item in group) / max(1, len(group)), 4)


def _sweep(retrieved: list[tuple[dict, list[dict]]], top_k: int) -> list[dict]:
    rows = []
    for step in range(1, 19):
        threshold = round(step * 0.05, 2)
        results = _evaluate(retrieved, threshold, top_k)
        in_scope = [item for item in results if item["category"] not in NO_ANSWER]
        rows.append(
            {
                "threshold": threshold,
                "recallAt5": round(sum(item["recall_at_5"] for item in in_scope) / len(in_scope), 4),
                "outOfScopeRefusal": _refusal_rate(results, "out_of_scope"),
                "unanswerableRefusal": _refusal_rate(results, "unanswerable"),
            }
        )
    return rows


def _score_range(retrieved: list[tuple[dict, list[dict]]]) -> dict[str, dict]:
    """每题最高分的分布：有答案的题与没答案的题能否分开。"""
    groups: dict[str, list[float]] = {}
    for question, docs in retrieved:
        category = question["category"] if question["category"] in NO_ANSWER else "in_scope"
        groups.setdefault(category, []).append(float(docs[0]["score"]) if docs else 0.0)
    return {
        name: {
            "min": round(min(scores), 4),
            "median": round(statistics.median(scores), 4),
            "max": round(max(scores), 4),
        }
        for name, scores in groups.items()
    }


def _by_category(items: list[dict]) -> dict[str, dict]:
    buckets: dict[str, list[dict]] = {}
    for item in items:
        buckets.setdefault(item["category"], []).append(item)
    return {
        category: {
            "count": len(group),
            "recallAt5": round(sum(i["recall_at_5"] for i in group) / len(group), 4),
            "coverageAt5": round(statistics.fmean(i["coverage_at_5"] for i in group), 4),
            "mrr": round(statistics.fmean(i["mrr"] for i in group), 4),
            "citationAccuracy": round(sum(i["citation_hit"] for i in group) / len(group), 4),
        }
        for category, group in sorted(buckets.items())
    }


def _print_thresholds(report: dict) -> None:
    metrics = report["metrics"]
    print(f"覆盖率@5={metrics['coverageAt5']}（" + "，".join(
        f"{name} {row['coverageAt5']}" for name, row in report["byCategory"].items()
    ) + "）")
    print(
        f"检索P50={metrics['retrievalP50Ms']}ms；重排超过线上 {metrics['onlineRerankTimeoutMs']}ms 超时的有 "
        f"{metrics['rerankOverOnlineTimeout']}/{metrics['questions']} 题"
    )
    if metrics["scoredQuestions"] < metrics["questions"]:
        print(f"门槛统计已排除 {metrics['questions'] - metrics['scoredQuestions']} 道重排降级的题")
    names = {"in_scope": "有答案", "out_of_scope": "越界", "unanswerable": "资料里没有"}
    print("每题最高分：" + "；".join(
        f"{names[name]} {row['min']}~{row['max']}（中位 {row['median']}）"
        for name, row in metrics["scoreRange"].items()
    ))
    print("门槛  Recall@5  越界拒答  资料里没有时拒答")
    for row in metrics["thresholdSweep"]:
        print(
            f"{row['threshold']:.2f}  {row['recallAt5']:<8}  {row['outOfScopeRefusal']:<8}  "
            f"{row['unanswerableRefusal']}"
        )
    print(f"当前门槛 {metrics['minRelevance']}：资料里没有时拒答率={metrics['unanswerableRefusalRate']}")


def _print_real_calls(report: dict) -> None:
    """重排和检索失败都会静默降级，这里如实打印，避免把降级结果当成真实模型的成绩。"""
    metrics = report["metrics"]
    modes = metrics["retrievalModes"]
    print("检索模式：" + "，".join(f"{mode}={count}" for mode, count in sorted(modes.items())))
    rerank = report["config"]["rerank"]
    if rerank["mode"] != "real":
        return
    failed = metrics["rerankFallbacks"]
    reason = f"，最近错误：{metrics['lastRerankError']}" if failed else ""
    print(f"重排模型 {rerank['model']}：失败或超时 {failed} 次{reason}")
    degraded = sum(count for mode, count in modes.items() if mode == "keyword-fallback")
    if failed or degraded:
        print(f"[注意] 有 {failed} 次重排、{degraded} 次检索已降级，本次分数不能算真实模型的成绩")


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--corpus", default=str(ROOT / "evals" / "corpus_m5.json"))
    parser.add_argument("--golden", default=str(ROOT / "evals" / "golden_m5.jsonl"))
    parser.add_argument("--workdir", default=str(ROOT / ".rag-eval"))
    parser.add_argument("--output", default="")
    parser.add_argument("--qdrant-mode", default="local", choices=["local", "remote"])
    parser.add_argument("--embedding-mode", default="", choices=["", "auto", "real", "mock"])
    parser.add_argument("--rerank-mode", default="", choices=["", "auto", "real", "mock"])
    parser.add_argument(
        "--rerank-timeout-ms",
        type=int,
        default=500,
        help="线上默认 500；评估排序质量时可调大，避免网络慢导致重排被跳过",
    )
    parser.add_argument("--min-relevance", type=float, default=None, help="相关度门槛，默认用线上配置")
    parser.add_argument("--keep", action="store_true")
    parser.add_argument("--no-gate", action="store_true", help="不因指标未达标而返回非 0")
    args = parser.parse_args()

    report = asyncio.run(run(args))
    text = json.dumps(report, ensure_ascii=False, indent=2)
    if args.output:
        output = Path(args.output)
        output.parent.mkdir(parents=True, exist_ok=True)
        output.write_text(text, encoding="utf-8")
    metrics = report["metrics"]
    print(
        "Recall@5={recallAt5} MRR={mrr} nDCG@10={ndcgAt10} "
        "引用准确率={citationAccuracy} 检索P95={retrievalP95Ms}ms "
        "越界拒答率={outOfScopeRefusalRate}".format(**metrics)
    )
    print(
        f"embedding={report['config']['embedding']['mode']} "
        f"rerank={report['config']['rerank']['mode']} "
        f"collection={report['config']['collection']} passed={report['passed']}"
    )
    _print_thresholds(report)
    _print_real_calls(report)
    if not report["passed"] and not args.no_gate:
        sys.exit(1)


if __name__ == "__main__":
    main()
