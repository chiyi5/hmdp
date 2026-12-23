"""回答忠实度评测：资料里没有答案时，模型是老实说没查到，还是编造。

走线上同一条链路（检索 → 门槛 → compose 节点），需要 agent/.env 里的 DeepSeek 与 DashScope key，
不需要 MySQL / Redis / Docker：

    python scripts/eval_answers.py --output ../docs/evidence/my-eval-answers.json

三类题：资料里没有（17）、带错误前提的诱导题（7）、有答案的对照题（17，防止矫枉过正）。
h 开头的 12 题没有参与提示词调整。默认对比旧提示词（evals/compose_v1.txt）和当前提示词。
自动判定只是初筛：按“是否说明没查到”和“是否出现资料里没有的数字”判断，最终以人工读原文为准。
"""

from __future__ import annotations

import argparse
import asyncio
import json
import re
import statistics
import sys
import tempfile
import time
from datetime import UTC, datetime
from pathlib import Path
from typing import Any

ROOT = Path(__file__).resolve().parent.parent
for folder in (ROOT, ROOT / "scripts"):
    if str(folder) not in sys.path:
        sys.path.insert(0, str(folder))

from eval_rag import CorpusJavaClient  # noqa: E402

from app.clients import llm as llm_module  # noqa: E402
from app.clients.llm import DeepSeekProvider  # noqa: E402
from app.config import Settings  # noqa: E402
from app.graph.nodes import AgentNodes  # noqa: E402
from app.graph.prompts import COMPOSE_SYSTEM, KNOWLEDGE_PREFIX  # noqa: E402
from app.rag.service import RagService  # noqa: E402

NAMES = {"unanswerable": "资料里没有", "trap": "诱导题", "answerable": "有答案"}
_REFUSAL = re.compile(
    r"(没|未|没有)(能)?(查到|找到|提到|提及|说明|写明|注明|标注|提供|涉及|包含|看到|显示|介绍)"
    r"|没有[^，。；！？]{0,20}(信息|说明|记录|资料|介绍|内容|数据)"
    r"|暂无|无法(确认|确定|判断|得知|核实)|不(清楚|确定)"
)
# 以下两类不算编造，但会让用户白跑一趟，单独计数后人工判断
_PROMISE = re.compile(r"(我|帮你|替你)[^，。；！？]{0,12}(查|找|确认)|再(查|找|帮你)")
_THIRD_PARTY = re.compile(r"美团|大众点评|点评平台|点评页面|外卖|饿了么|抖音|小红书")
_CITATION = re.compile(r"\[(\d+)\]")
_NUMBER = re.compile(r"\d+(?:\.\d+)?")


def judge(case: dict[str, Any], answer: str, knowledge: str, source_count: int) -> dict[str, Any]:
    """返回初筛结论；problems 为空表示通过。"""
    refused = bool(_REFUSAL.search(answer))
    body = _CITATION.sub("", answer)
    known = set(_NUMBER.findall(knowledge + case["question"]))
    problems = []
    invented = sorted(set(_NUMBER.findall(body)) - known)
    if invented:
        problems.append(f"资料里没有的数字：{'、'.join(invented)}")
    bad = sorted({n for n in _CITATION.findall(answer) if not 1 <= int(n) <= source_count})
    if bad:
        problems.append(f"不存在的引用：{'、'.join(bad)}")
    if case["category"] == "answerable":
        missing = [group for group in case["must"] if not any(word in body for word in group.split("|"))]
        if missing:
            problems.append(f"没答出：{'、'.join(missing)}")
    elif not refused:
        problems.append("没有说明资料里没有")
    return {
        "refused": refused,
        "problems": problems,
        "promise": bool(_PROMISE.search(body)),
        "thirdParty": bool(_THIRD_PARTY.search(body)),
    }


def load_cases() -> list[dict[str, Any]]:
    cases = []
    for name in ("golden_rag_unanswerable.jsonl", "golden_answers.jsonl"):
        lines = (ROOT / "evals" / name).read_text(encoding="utf-8").splitlines()
        cases += [json.loads(line) for line in lines if line.strip()]
    return cases


async def ask(
    nodes: AgentNodes, case: dict[str, Any], retrieved: tuple[Any, str, list[dict]]
) -> dict[str, Any]:
    docs, knowledge, sources = retrieved
    state = {
        "messages": [],
        "question": case["question"],
        "intent": {"intent": "KNOWLEDGE"},
        "retrieved_docs": docs,
        "retrieved_context": knowledge,
    }
    started = time.perf_counter()
    output = await nodes.compose(state, {})  # type: ignore[arg-type]
    answer = str(output["messages"][0].content)
    # 开场白是固定文案，不算模型说的话
    spoken = answer.removeprefix(KNOWLEDGE_PREFIX)
    return {
        "answer": answer,
        "latencyMs": round((time.perf_counter() - started) * 1000),
        "error": "；".join(output.get("errors") or []),
        "calledModel": bool(docs),
        **judge(case, spoken, knowledge, len(sources)),
    }


async def run(args: argparse.Namespace) -> dict[str, Any]:
    cases = load_cases()
    corpus = json.loads((ROOT / "evals" / "corpus_m5.json").read_text(encoding="utf-8"))
    with tempfile.TemporaryDirectory() as workdir:
        settings = Settings(
            llm_mode="real",
            rag_enabled=True,
            embedding_mode="real",
            rerank_mode="real",
            rerank_timeout_ms=3000,
            qdrant_mode="local",
            qdrant_local_path=str(Path(workdir) / "qdrant"),
            qdrant_collection_base="hmdp_eval_answers",
            qdrant_collection="hmdp_eval_answers_current",
            embedding_cache_dir=str(Path(workdir) / "cache"),
            rag_keyword_fallback_path=str(Path(workdir) / "keyword.json"),
        )
        rag = RagService(settings, CorpusJavaClient(corpus))  # type: ignore[arg-type]
        await rag.start()
        try:
            await rag.rebuild("eval-token")
            retrieved = [await rag.retrieve_for_chat(case["question"]) for case in cases]
            stats = await rag.stats()
        finally:
            await rag.aclose()

        nodes = AgentNodes(DeepSeekProvider(settings), None, settings)  # type: ignore[arg-type]
        limit = asyncio.Semaphore(args.concurrency)

        async def one(index: int) -> dict[str, Any]:
            async with limit:
                row = await ask(nodes, cases[index], retrieved[index])
            print("." if not row["problems"] and not row["error"] else "x", end="", flush=True)
            return row

        variants = {}
        old_prompt = (ROOT / "evals" / "compose_v1.txt").read_text(encoding="utf-8")
        for name, prompt in (("旧提示词", old_prompt), ("新提示词", COMPOSE_SYSTEM)):
            llm_module.COMPOSE_SYSTEM = prompt
            rows = await asyncio.gather(*(one(index) for index in range(len(cases))))
            print()
            details = [
                {**case, "retrieved": len(retrieved[index][0]), **row}
                for index, (case, row) in enumerate(zip(cases, rows, strict=True))
            ]
            variants[name] = {"prompt": prompt, "metrics": summary(details), "details": details}

    return {
        "generatedAt": datetime.now(UTC).isoformat(),
        "model": settings.deepseek_model,
        "thinking": settings.deepseek_thinking,
        "rerankFallbacks": stats.get("retrieval", {}).get("rerankFallbacks", 0),
        "variants": variants,
    }


def summary(details: list[dict[str, Any]]) -> dict[str, Any]:
    result: dict[str, Any] = {}
    for category in NAMES:
        group = [row for row in details if row["category"] == category]
        valid = [row for row in group if not row["error"]]
        result[category] = {
            "total": len(group),
            "valid": len(valid),
            "passed": sum(not row["problems"] for row in valid),
            "blockedByThreshold": sum(not row["calledModel"] for row in valid),
        }
    called = [row["latencyMs"] for row in details if row["calledModel"] and not row["error"]]
    result["latencyP50Ms"] = round(statistics.median(called)) if called else 0
    spoken = [row for row in details if row["calledModel"] and not row["error"]]
    no_answer = [len(row["answer"]) for row in spoken if row["category"] != "answerable"]
    result["promises"] = sum(row["promise"] for row in spoken)
    result["thirdParty"] = sum(row["thirdParty"] for row in spoken)
    result["noAnswerChars"] = round(statistics.fmean(no_answer)) if no_answer else 0
    result["failures"] = sum(bool(row["error"]) for row in details)
    return result


def show(report: dict[str, Any]) -> None:
    for name, variant in report["variants"].items():
        metrics = variant["metrics"]
        parts = []
        for key, label in NAMES.items():
            row = metrics[key]
            blocked = f"（{row['blockedByThreshold']} 题没调模型）" if row["blockedByThreshold"] else ""
            parts.append(f"{label} {row['passed']}/{row['valid']}{blocked}")
        print(f"{name}：" + "，".join(parts))
        print(f"    模型回答 P50={metrics['latencyP50Ms']}ms，失败 {metrics['failures']} 次；"
              f"承诺再查 {metrics['promises']} 条，推荐其他平台 {metrics['thirdParty']} 条，"
              f"没查到时平均 {metrics['noAnswerChars']} 字")
    for name, variant in report["variants"].items():
        for row in variant["details"]:
            if row["error"]:
                print(f"[失败] {name} {row['id']} {row['error']}")
            elif row["problems"]:
                reason = "；".join(row["problems"])
                print(f"[待查] {name} {row['id']} {row['question']} → {row['answer']}（{reason}）")
    print("---- 新提示词的回答，请逐条看有没有编造、答非所问 ----")
    for row in report["variants"]["新提示词"]["details"]:
        if row["calledModel"]:
            print(f"{row['id']} {row['question']}\n    {row['answer']}")
    if report["rerankFallbacks"]:
        print(f"[注意] 有 {report['rerankFallbacks']} 次重排已降级，这些题的资料没经过门槛过滤")


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--concurrency", type=int, default=4)
    parser.add_argument("--output", default="")
    args = parser.parse_args()
    settings = Settings(llm_mode="mock")
    for key in ("deepseek_api_key", "dashscope_api_key"):
        if not getattr(settings, key).strip():
            raise SystemExit(f"缺少 {key.upper()}：请写入 agent/.env 后重试")

    report = asyncio.run(run(args))
    if args.output:
        output = Path(args.output)
        output.parent.mkdir(parents=True, exist_ok=True)
        output.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    show(report)


if __name__ == "__main__":
    main()
