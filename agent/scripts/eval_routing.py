"""意图识别与多轮改写评测：对比“只用规则”和“规则 + 真实模型”。

只需要 DeepSeek key（写在 agent/.env 的 DEEPSEEK_API_KEY），不需要 MySQL / Redis / Docker：

    python scripts/eval_routing.py --output ../docs/evidence/my-eval-routing.json

判定逻辑与线上一致：规则能解释整句才走规则，否则交给模型；超时或报错退回规则，并计入失败数。
"""

from __future__ import annotations

import argparse
import asyncio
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

from app.clients import llm as llm_module  # noqa: E402
from app.clients.llm import RULE_CONFIDENT, DeepSeekProvider, rule_route, trust_llm_slots  # noqa: E402
from app.config import Settings  # noqa: E402
from app.domain import IntentResult, TokenUsage  # noqa: E402
from app.graph.followup import accept_rewrite  # noqa: E402


def mistakes(case: dict[str, Any], result: IntentResult) -> list[str]:
    problems = []
    if result.intent.value not in case["intents"]:
        problems.append(f"意图={result.intent.value}，应为 {'/'.join(case['intents'])}")
    if "keyword" in case:
        expected, actual = case["keyword"], result.slots.keyword
        same = expected == actual or bool(expected and actual and (expected in actual or actual in expected))
        if not same:
            problems.append(f"关键词={actual}，应为 {expected}")
    if "price" in case and case["price"] != result.slots.max_avg_price:
        problems.append(f"预算={result.slots.max_avg_price}，应为 {case['price']}")
    return problems


def rewrite_mistakes(case: dict[str, Any], text: str) -> list[str]:
    problems = [
        f"缺少“{group}”" for group in case["include"] if not any(word in text for word in group.split("|"))
    ]
    return problems + [f"不该出现“{word}”" for word in case["exclude"] if word in text]


async def timed(coroutine: Any, limit_seconds: float) -> tuple[Any, float, str]:
    started = time.perf_counter()
    try:
        async with asyncio.timeout(limit_seconds):
            value = await coroutine
        error = ""
    except Exception as exc:  # noqa: BLE001 - 与线上一致：任何失败都降级
        value, error = None, f"{exc.__class__.__name__}: {str(exc)[:160]}".rstrip(": ")
    return value, (time.perf_counter() - started) * 1000, error


async def run(args: argparse.Namespace) -> dict[str, Any]:
    if args.prompts:
        old = json.loads(Path(args.prompts).read_text(encoding="utf-8"))
        llm_module.ROUTE_SYSTEM, llm_module.REWRITE_SYSTEM = old["route"], old["rewrite"]
    settings = Settings(llm_mode="real")
    provider = DeepSeekProvider(settings)
    lines = Path(args.golden).read_text(encoding="utf-8").splitlines()
    cases = [json.loads(line) for line in lines if line.strip()]
    usage = TokenUsage()
    details: list[dict[str, Any]] = []

    for case in cases:
        row: dict[str, Any] = {"id": case["id"], "type": case["type"], "text": case["text"]}
        if case["type"] == "route":
            rule = rule_route(case["text"])
            final = rule
            row["source"] = "rule" if rule.confidence >= RULE_CONFIDENT else "llm"
            row["ruleOnlyMistakes"] = mistakes(case, rule)
            if row["source"] == "llm":
                routed, row["latencyMs"], row["error"] = await timed(
                    provider.route(case["text"], {"tags": []}, usage), args.timeout
                )
                final = trust_llm_slots(routed, rule) if routed else rule
            row["result"] = {
                "intent": final.intent.value,
                "keyword": final.slots.keyword,
                "price": final.slots.max_avg_price,
            }
            row["mistakes"] = mistakes(case, final)
        else:
            row["source"] = "llm"
            rewritten, row["latencyMs"], row["error"] = await timed(
                provider.rewrite(case["text"], case["history"], usage), args.timeout
            )
            row["result"] = accept_rewrite(case["text"], rewritten or "")
            row["ruleOnlyMistakes"] = rewrite_mistakes(case, case["text"])
            row["mistakes"] = rewrite_mistakes(case, row["result"])
        details.append(row)
        print("." if not row["mistakes"] else "x", end="", flush=True)
    print()

    called = [row for row in details if row["source"] == "llm"]
    latencies = sorted(row["latencyMs"] for row in called)
    return {
        "generatedAt": datetime.now(UTC).isoformat(),
        "golden": Path(args.golden).name,
        "prompts": Path(args.prompts).name if args.prompts else "current",
        "model": settings.deepseek_model,
        "thinking": settings.deepseek_thinking,
        "timeoutSeconds": args.timeout,
        "metrics": {
            "route": summary([row for row in details if row["type"] == "route"]),
            "rewrite": summary([row for row in details if row["type"] == "rewrite"]),
            "llmCalls": len(called),
            "llmFailures": sum(bool(row["error"]) for row in called),
            "latencyP50Ms": round(statistics.median(latencies)) if latencies else 0,
            "latencyP95Ms": round(latencies[math.ceil(0.95 * len(latencies)) - 1]) if latencies else 0,
            "tokens": {"input": usage.input, "output": usage.output},
        },
        "details": details,
    }


def summary(rows: list[dict[str, Any]]) -> dict[str, Any]:
    return {
        "total": len(rows),
        "byRule": sum(row["source"] == "rule" for row in rows),
        "ruleOnlyCorrect": sum(not row["ruleOnlyMistakes"] for row in rows),
        "correct": sum(not row["mistakes"] for row in rows),
    }


def show(report: dict[str, Any]) -> None:
    metrics = report["metrics"]
    route, rewrite = metrics["route"], metrics["rewrite"]

    def ratio(part: int, total: int) -> str:
        return f"{part}/{total} ({part / total:.1%})" if total else "0/0"

    for row in report["details"]:
        if row["mistakes"]:
            print(f"[错] {row['id']} {row['text']} → {row['result']}：{'；'.join(row['mistakes'])}")
    print(f"题集={report['golden']} 提示词={report['prompts']}")
    print(
        f"意图识别：只用规则 {ratio(route['ruleOnlyCorrect'], route['total'])} → "
        f"规则+模型 {ratio(route['correct'], route['total'])}（其中 {route['byRule']} 题没调模型）"
    )
    print(
        f"追问改写：不改写 {ratio(rewrite['ruleOnlyCorrect'], rewrite['total'])} → "
        f"模型改写 {ratio(rewrite['correct'], rewrite['total'])}"
    )
    print(
        f"模型={report['model']} 调用 {metrics['llmCalls']} 次，失败或超时 {metrics['llmFailures']} 次，"
        f"耗时 P50={metrics['latencyP50Ms']}ms P95={metrics['latencyP95Ms']}ms，"
        f"token 输入 {metrics['tokens']['input']} 输出 {metrics['tokens']['output']}"
    )
    errors = Counter(row["error"] for row in report["details"] if row.get("error"))
    if errors:
        top_err = errors.most_common(1)[0][0]
        print(f"[注意] 失败的题已退回规则，分数不能完全算模型的成绩。最常见的错误：{top_err}")


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--golden", default=str(ROOT / "evals" / "golden_routing.jsonl"))
    parser.add_argument("--prompts", default="", help="用旧提示词跑一遍做对比，如 evals/prompts_v1.json")
    parser.add_argument("--timeout", type=float, default=3.0, help="单次模型调用超时，默认与线上一致")
    parser.add_argument("--output", default="")
    args = parser.parse_args()
    if not Settings(llm_mode="mock").deepseek_api_key.strip():
        raise SystemExit("缺少 DEEPSEEK_API_KEY：请在 ~/.hmdp/hmdp.env 配置环境变量后重试")

    report = asyncio.run(run(args))
    if args.output:
        output = Path(args.output)
        output.parent.mkdir(parents=True, exist_ok=True)
        output.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    show(report)


if __name__ == "__main__":
    main()
