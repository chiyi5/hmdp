"""LangGraph 节点：防护、上下文、路由、规划、执行、写操作确认与恢复、反思、生成（M4 + M5 + M6）。"""

from __future__ import annotations

import asyncio
import json
import re
import uuid
from typing import TYPE_CHECKING, Any

import structlog
from langchain_core.messages import AIMessage, RemoveMessage
from langchain_core.runnables import RunnableConfig
from langgraph.types import interrupt

from ..clients.java_client import ToolContext
from ..clients.llm import RULE_CONFIDENT, LLMProvider, rule_plan, rule_route, trust_llm_slots
from ..config import Settings
from ..domain import Intent, IntentResult, PlanResult, Slots, TokenUsage, ToolResult
from ..tools.registry import ToolRegistry
from . import followup
from .guards import detect_injection, guard_output, mask_pii
from .prompts import (
    CHITCHAT_REPLY,
    KNOWLEDGE_EMPTY_REPLY,
    KNOWLEDGE_PREFIX,
    ORDER_PENDING_REPLY,
    OUT_OF_SCOPE_REPLY,
    WRITE_REJECTED_REPLY,
)
from .state import AgentState

if TYPE_CHECKING:
    from ..rag.service import RagService

logger = structlog.get_logger(__name__)

_DISPLAY_NAMES = {
    "search_shops": "正在搜索附近店铺",
    "get_shop_detail": "正在查询店铺详情",
    "list_vouchers": "正在查询优惠券",
    "get_order_result": "正在查询秒杀排队结果",
    "get_profile": "正在读取个人偏好",
    "update_preference": "正在保存个人偏好",
    "claim_voucher": "正在领取优惠券",
    "seckill_voucher": "正在提交秒杀请求",
}
_DIRECT_INTENTS = {Intent.OUT_OF_SCOPE, Intent.CHITCHAT}
_SENTENCE = re.compile(r"(?<=[。！？])")
_SPICY_KEYWORDS = ("火锅", "川菜", "湘菜", "串串", "麻辣", "香辣", "辣")


class AgentNodes:
    def __init__(
        self,
        llm: LLMProvider,
        registry: ToolRegistry,
        settings: Settings,
        rag: RagService | None = None,
    ) -> None:
        self._llm = llm
        self._registry = registry
        self._settings = settings
        self._rag = rag

    async def guard_input(self, state: AgentState, config: RunnableConfig) -> dict[str, Any]:
        text = _last_user_text(state)
        errors = list(state.get("errors") or [])
        blocked = None
        if len(text) > self._settings.chat_max_chars:
            blocked = f"输入超过 {self._settings.chat_max_chars} 字"
        else:
            injection = detect_injection(text)
            if injection:
                blocked = "输入包含疑似提示注入"
                errors.append(f"guard_input: injection={injection}")
        updates: dict[str, Any] = {}
        if blocked:
            intent = IntentResult(
                intent=Intent.OUT_OF_SCOPE, slots=Slots(), confidence=1.0, reason=blocked
            )
            updates.update(
                {"intent": intent.model_dump(mode="json"), "slots": {}, "errors": errors}
            )
        elif errors:
            updates["errors"] = errors
        return updates

    async def load_context(self, state: AgentState, config: RunnableConfig) -> dict[str, Any]:
        """M6-04：只加载 Top 8 偏好标签，严禁传入原始对话与 PII。"""
        ctx = _tool_context(state, config)
        profile: dict[str, Any] = {"tags": []}
        result = await self._registry.load_profile(ctx, limit=8)
        if result.ok and isinstance(result.data, dict):
            raw_tags = result.data.get("tags") or []
            profile = {"tags": _sanitize_profile_tags(raw_tags)[:8]}
        return {"profile": profile}

    async def resolve_followup(self, state: AgentState, config: RunnableConfig) -> dict[str, Any]:
        """多轮追问改写：先规则、后模型；指代不清就反问。"""
        text = _last_user_text(state)
        messages = state.get("messages") or []
        history = followup.recent_history(messages)
        focus_shop = state.get("focus_shop")
        result = followup.resolve(
            text,
            shops=state.get("last_shops") or [],
            vouchers=state.get("last_vouchers") or [],
            focus_shop=focus_shop,
            last_search=state.get("last_search"),
            has_history=bool(history),
            asked=str(state.get("asked_question") or ""),
        )
        updates: dict[str, Any] = {
            "question": result.question,
            "clarification": result.clarification,
            "asked_question": text if result.clarification else "",
            "focus_shop": result.focus_shop or focus_shop,
            # 只保留最近几轮，避免长会话无限增长
            "messages": [
                RemoveMessage(id=message.id)
                for message in messages[: -(followup.HISTORY_TURNS * 2 + 1)]
            ],
        }
        if not result.needs_llm:
            return updates

        usage = TokenUsage()
        try:
            rewritten = await asyncio.wait_for(self._llm.rewrite(text, history, usage), timeout=3.0)
            updates["question"] = followup.accept_rewrite(text, rewritten)
        except Exception as exc:  # noqa: BLE001 - 改写失败就按原句处理
            _log_llm_fallback("rewrite", exc, state)
            errors = list(state.get("errors") or [])
            updates["errors"] = [*errors, f"resolve_followup fallback: {exc.__class__.__name__}"]
        updates["llm_call_count"] = _int(state, "llm_call_count") + 1
        updates["token_usage"] = _add_usage(state, usage)
        return updates

    async def route_intent(self, state: AgentState, config: RunnableConfig) -> dict[str, Any]:
        existing = state.get("intent") or {}
        if existing:
            return {}

        text = _question(state)
        profile = state.get("profile") or {}
        usage = TokenUsage()
        errors = list(state.get("errors") or [])
        llm_calls = _int(state, "llm_call_count")

        fast = rule_route(text)
        if self._settings.fast_path_enabled and fast.confidence >= RULE_CONFIDENT:
            return {
                "rule_routed": True,
                **_search_memory(fast),
                "intent": fast.model_dump(mode="json"),
                "slots": fast.slots.model_dump(mode="json"),
                "llm_call_count": llm_calls,
                "token_usage": _add_usage(state, usage),
                "errors": errors,
            }

        try:
            if llm_calls >= self._settings.graph_max_llm_calls:
                raise RuntimeError("LLM 调用预算已用尽")
            routed = await asyncio.wait_for(self._llm.route(text, profile, usage), timeout=3.0)
            result = trust_llm_slots(routed, fast)
            llm_calls += 1
        except Exception as exc:  # noqa: BLE001 - 模型失败必须降级而不是中断
            _log_llm_fallback("route", exc, state)
            result = fast
            errors.append(f"route_intent fallback: {exc.__class__.__name__}")
        return {
            **_search_memory(result),
            "intent": result.model_dump(mode="json"),
            "slots": result.slots.model_dump(mode="json"),
            "llm_call_count": llm_calls,
            "token_usage": _add_usage(state, usage),
            "errors": errors,
        }

    async def answer_direct(self, state: AgentState, config: RunnableConfig) -> dict[str, Any]:
        intent = _intent(state).intent
        if state.get("clarification"):
            text = str(state["clarification"])
        elif intent == Intent.CHITCHAT:
            text = CHITCHAT_REPLY
        elif intent == Intent.ORDER:
            text = ORDER_PENDING_REPLY
        else:
            text = OUT_OF_SCOPE_REPLY
        await _stream_text(config, text)
        return {"messages": [AIMessage(content=text)]}

    async def retrieve_knowledge(self, state: AgentState, config: RunnableConfig) -> dict[str, Any]:
        """KNOWLEDGE 意图：检索 → 重排 → 引用；检索失败降级为空结果而不是报错。"""
        text = _question(state)
        slots = state.get("slots") or {}
        errors = list(state.get("errors") or [])
        docs: list[dict[str, Any]] = []
        context = ""
        sources: list[dict[str, Any]] = []
        if self._rag is None or not self._settings.rag_enabled:
            errors.append("retrieve_knowledge: rag disabled")
        else:
            try:
                docs, context, sources = await asyncio.wait_for(
                    self._rag.retrieve_for_chat(text, slots),
                    timeout=2.5,
                )
            except Exception as exc:  # noqa: BLE001
                errors.append(f"retrieve_knowledge fallback: {exc.__class__.__name__}")
        if sources:
            await _emit(config, "sources", {"items": sources})
        return {
            "retrieved_docs": docs,
            "retrieved_context": context,
            "citations": sources,
            "step_count": _int(state, "step_count") + 1,
            "errors": errors,
        }

    async def prepare_write(self, state: AgentState, config: RunnableConfig) -> dict[str, Any]:
        """M6-05/06/07：查券并构造待确认摘要，不执行任何写操作。"""
        intent = _intent(state)
        slots = intent.slots
        is_seckill = slots.action == "seckill" or intent.intent == Intent.ORDER
        tool_name = "seckill_voucher" if is_seckill else "claim_voucher"
        ctx = _tool_context(state, config)
        sink = _sink(config)
        errors = list(state.get("errors") or [])

        args: dict[str, Any] = {}
        if slots.voucher_id:
            args["voucher_id"] = slots.voucher_id
        elif slots.shop_id:
            args["shop_id"] = slots.shop_id
        else:
            return {
                "pending_action": None,
                "tool_results": [
                    ToolResult(
                        tool=tool_name,
                        ok=False,
                        code="INVALID_ARGUMENT",
                        message="请先指定要领取或秒杀的优惠券编号或店铺",
                    ).model_dump(mode="json")
                ],
                "errors": errors,
            }

        if sink:
            await sink.emit(
                "tool_start",
                {
                    "tool": "list_vouchers",
                    "displayName": "正在核对优惠券信息",
                    "argsSummary": _summarize(args),
                },
            )
        lookup = await self._registry.execute("list_vouchers", args, ctx)
        if sink:
            await sink.emit(
                "tool_end",
                {
                    "tool": "list_vouchers",
                    "ok": lookup.ok,
                    "latencyMs": lookup.latency_ms,
                    "errorCode": None if lookup.ok else lookup.code,
                },
            )

        voucher = _pick_voucher(lookup, prefer_seckill=is_seckill)
        if voucher is None:
            return {
                "pending_action": None,
                "tool_results": [
                    ToolResult(
                        tool=tool_name,
                        ok=False,
                        code=lookup.code if not lookup.ok else "VOUCHER_NOT_FOUND",
                        message=lookup.message if not lookup.ok else "未找到可操作的优惠券",
                    ).model_dump(mode="json")
                ],
                "tool_call_count": _int(state, "tool_call_count") + 1,
                "step_count": _int(state, "step_count") + 1,
                "errors": errors,
            }

        # 根据券的实际类型纠偏：type=1 为秒杀券，type=0 为普通券
        actual_seckill = voucher.get("type") == 1 or (voucher.get("type") is None and is_seckill)
        tool_name = "seckill_voucher" if actual_seckill else "claim_voucher"
        # Java VoucherSummary 的字段名是 voucherId
        voucher_id = int(voucher.get("voucherId") or slots.voucher_id or 0)
        title = str(voucher.get("title") or f"优惠券 #{voucher_id}")
        pay_val = voucher.get("payValue")
        actual_val = voucher.get("actualValue")
        action_id = f"act-{uuid.uuid4().hex[:12]}"
        action_verb = "参与秒杀" if actual_seckill else "领取"
        summary = f"确认{action_verb}「{title}」？"
        pending = {
            "actionId": action_id,
            "tool": tool_name,
            "voucherId": voucher_id,
            "summary": summary,
            "details": {
                "voucherId": voucher_id,
                "shopId": voucher.get("shopId"),
                "title": title,
                "subTitle": voucher.get("subTitle"),
                "payValue": pay_val,
                "actualValue": actual_val,
                "stock": voucher.get("stock"),
                "type": voucher.get("type"),
                "consequence": (
                    "秒杀将进入异步排队，结果自动刷新；每人限购一单"
                    if actual_seckill
                    else "领取后可在卡包查看，每人限领一张"
                ),
            },
            "expiresIn": 120,
        }
        return {
            "pending_action": pending,
            "tool_call_count": _int(state, "tool_call_count") + 1,
            "step_count": _int(state, "step_count") + 1,
            "errors": errors,
        }

    async def confirm_write(self, state: AgentState, config: RunnableConfig) -> dict[str, Any]:
        """M6-07：写操作前通过 LangGraph interrupt() 暂停图，等待 /chat/resume 恢复。"""
        pending = state.get("pending_action")
        if not pending:
            return {"write_approved": None}
        decision = interrupt(pending)
        if not isinstance(decision, dict):
            return {"write_approved": False}
        same_action = str(decision.get("actionId") or "") == str(pending.get("actionId") or "")
        approved = bool(decision.get("approved")) and same_action
        return {
            "write_approved": approved,
            "confirmed_at": decision.get("confirmedAt"),
        }

    async def execute_write(self, state: AgentState, config: RunnableConfig) -> dict[str, Any]:
        """M6-05/06/07：仅在用户确认通过后调用 Java 写接口（Idempotency-Key=actionId）。"""
        pending = state.get("pending_action") or {}
        action_id = str(pending.get("actionId") or "")
        tool_name = str(pending.get("tool") or "")
        voucher_id = int(pending.get("voucherId") or 0)
        details = pending.get("details") or {}
        sink = _sink(config)
        ctx = _tool_context(state, config, confirmed_at=state.get("confirmed_at"))
        errors = list(state.get("errors") or [])

        args = {"voucher_id": voucher_id, "idempotency_key": action_id}
        if sink:
            await sink.emit(
                "tool_start",
                {
                    "tool": tool_name,
                    "displayName": _DISPLAY_NAMES.get(tool_name, tool_name),
                    "argsSummary": _summarize({"voucherId": voucher_id, "actionId": action_id}),
                },
            )
        result = await self._registry.execute_write(tool_name, args, ctx)
        if sink:
            await sink.emit(
                "tool_end",
                {
                    "tool": tool_name,
                    "ok": result.ok,
                    "latencyMs": result.latency_ms,
                    "errorCode": None if result.ok else result.code,
                },
            )
            await _emit_write_card(sink, tool_name, result, details)
        if not result.ok:
            errors.append(f"{tool_name}: {result.code}")
        return {
            "pending_action": None,
            "tool_results": [result.model_dump(mode="json")],
            "tool_call_count": _int(state, "tool_call_count") + 1,
            "step_count": _int(state, "step_count") + 1,
            "errors": errors,
        }

    async def answer_rejected(self, state: AgentState, config: RunnableConfig) -> dict[str, Any]:
        await _stream_text(config, WRITE_REJECTED_REPLY)
        return {
            "pending_action": None,
            "write_approved": False,
            "messages": [AIMessage(content=WRITE_REJECTED_REPLY)],
        }

    async def plan(self, state: AgentState, config: RunnableConfig) -> dict[str, Any]:
        errors = list(state.get("errors") or [])
        if (
            _int(state, "step_count") >= self._settings.graph_max_steps
            or _int(state, "llm_call_count") >= self._settings.graph_max_llm_calls
            or _int(state, "tool_call_count") >= self._settings.graph_max_tool_calls
        ):
            errors.append("plan: budget exhausted")
            return {"plan": [], "budget_exceeded": True, "errors": errors}

        next_calls = state.get("next_calls") or []
        if next_calls:
            return {
                "plan": next_calls,
                "next_calls": [],
                "need_replan": False,
                "step_count": _int(state, "step_count") + 1,
                "errors": errors,
            }

        text = _question(state)
        intent = _intent(state)
        retry = _int(state, "grade_retry") > 0
        usage = TokenUsage()
        plan: PlanResult | None = None

        if self._settings.fast_path_enabled and state.get("rule_routed") and not retry:
            fast_plan = rule_plan(text, intent, retry=False)
            fast_calls = _validated_read_calls(self._registry, fast_plan)
            if fast_calls:
                return {
                    "plan": fast_calls,
                    "need_replan": False,
                    "step_count": _int(state, "step_count") + 1,
                    "errors": errors,
                }

        if retry:
            fallback = rule_plan(text, intent, retry=True)
            calls = _validated_read_calls(self._registry, fallback)
            return {
                "relaxed_price": intent.slots.max_avg_price,
                "plan": calls,
                "need_replan": False,
                "step_count": _int(state, "step_count") + 1,
                "errors": errors,
            }

        try:
            plan = await asyncio.wait_for(
                self._llm.plan(
                    text, intent, self._registry.schemas(include_writes=False), usage, retry=retry
                ),
                timeout=4.0,
            )
        except Exception as exc:  # noqa: BLE001
            _log_llm_fallback("plan", exc, state)
            errors.append(f"plan fallback: {exc.__class__.__name__}")

        calls: list[dict[str, Any]] = []
        if plan is not None:
            for call in plan.calls[:3]:
                model, error = self._registry.validate(call.name, call.arguments)
                if model is None:
                    errors.append(f"plan invalid: {error}")
                    continue
                grounded = _grounded_arguments(call.name, model.model_dump(mode="json"), state)
                if grounded is None:
                    errors.append(f"plan ungrounded: {call.name}")
                    continue
                calls.append({"name": call.name, "arguments": grounded})
            tags = intent.slots.preference_tags
            if calls and tags and all(call["name"] != "update_preference" for call in calls):
                # 用户明确说了偏好，不能因为模型漏规划而丢掉
                calls.append(
                    {"name": "update_preference", "arguments": {"tags": tags, "evidence": text[:120]}}
                )
        if not calls:
            fallback = rule_plan(text, intent, retry=retry)
            calls = _validated_read_calls(self._registry, fallback)
        return {
            "plan": calls,
            "need_replan": False,
            "llm_call_count": _int(state, "llm_call_count") + (1 if plan is not None else 0),
            "token_usage": _add_usage(state, usage),
            "errors": errors,
        }

    async def execute_tools(self, state: AgentState, config: RunnableConfig) -> dict[str, Any]:
        calls = list(state.get("plan") or [])
        remaining = self._settings.graph_max_tool_calls - _int(state, "tool_call_count")
        errors = list(state.get("errors") or [])
        if remaining <= 0:
            return {
                "tool_results": [],
                "budget_exceeded": True,
                "errors": errors + ["execute_tools: tool budget exhausted"],
            }
        calls = calls[:remaining]
        ctx = _tool_context(state, config)
        sink = _sink(config)
        profile = state.get("profile") or {}
        parsed = _intent(state)
        intent = parsed.intent
        excluded = parsed.slots.exclude_keywords

        async def run_one(call: dict[str, Any]) -> ToolResult:
            name = call["name"]
            arguments = call.get("arguments") or {}
            if sink:
                await sink.emit(
                    "tool_start",
                    {
                        "tool": name,
                        "displayName": _DISPLAY_NAMES.get(name, name),
                        "argsSummary": _summarize(arguments),
                    },
                )
            result = await self._registry.execute(name, arguments, ctx)
            if name == "search_shops" and result.ok and excluded:
                result = _drop_excluded(result, excluded)
            # M6-04：推荐意图下结合用户画像对店铺排序加权
            if name == "search_shops" and result.ok and intent == Intent.RECOMMEND:
                result = _apply_profile_ranking(result, profile)
            if sink:
                await sink.emit(
                    "tool_end",
                    {
                        "tool": name,
                        "ok": result.ok,
                        "latencyMs": result.latency_ms,
                        "errorCode": None if result.ok else result.code,
                    },
                )
                await _emit_read_cards(sink, name, result)
            return result

        results = await asyncio.gather(*(run_one(call) for call in calls))
        for result in results:
            if not result.ok:
                errors.append(f"{result.tool}: {result.code}")
        return {
            **_result_memory(results),
            "tool_results": [result.model_dump(mode="json") for result in results],
            "tool_call_count": _int(state, "tool_call_count") + len(calls),
            "step_count": _int(state, "step_count") + 1,
            "errors": errors,
        }

    async def grade(self, state: AgentState, config: RunnableConfig) -> dict[str, Any]:
        results = state.get("tool_results") or []
        sufficient = any(_has_data(result) for result in results)
        # 查订单或写偏好不需要放宽重查
        non_retry_tools = {"get_order_result", "update_preference", "get_profile"}
        if any(result.get("tool") in non_retry_tools for result in results):
            sufficient = True
        retry = _int(state, "grade_retry")
        budget_ok = (
            retry < 2
            and _int(state, "step_count") < self._settings.graph_max_steps
            and _int(state, "tool_call_count") < self._settings.graph_max_tool_calls
        )
        updates: dict[str, Any] = {}
        next_calls = _second_step(_intent(state), results) if budget_ok else []
        if next_calls:
            return {"plan": [], "next_calls": next_calls, "need_replan": True}
        # 没查到且没有预算可放宽时，重查只会得到同样的结果
        searched_ok = any(item.get("tool") == "search_shops" and item.get("ok") for item in results)
        price = _intent(state).slots.max_avg_price
        nothing_to_relax = searched_ok and (price is None or state.get("relaxed_price") is not None)
        if sufficient or not budget_ok or not results or nothing_to_relax:
            updates["plan"] = []
            updates["need_replan"] = False
            return updates
        updates["grade_retry"] = retry + 1
        updates["plan"] = []
        updates["need_replan"] = True
        return updates

    async def compose(self, state: AgentState, config: RunnableConfig) -> dict[str, Any]:
        text = _question(state)
        profile = state.get("profile") or {}
        results = state.get("tool_results") or []
        docs = state.get("retrieved_docs") or []
        knowledge = state.get("retrieved_context") or ""
        usage = TokenUsage()
        errors = list(state.get("errors") or [])
        total_tokens = sum((state.get("token_usage") or {}).values())
        usage_ok = (
            _int(state, "llm_call_count") < self._settings.graph_max_llm_calls
            and total_tokens < self._settings.graph_max_tokens
        )

        if _intent(state).intent == Intent.KNOWLEDGE and not docs:
            await _stream_text(config, KNOWLEDGE_EMPTY_REPLY)
            return {"messages": [AIMessage(content=KNOWLEDGE_EMPTY_REPLY)], "errors": errors}

        prefix = _knowledge_prefix(docs) or _grounded_prefix(results, state.get("relaxed_price"))
        answer = ""
        if prefix:
            answer = prefix
            await _emit(config, "delta", {"text": prefix})

        generated = ""
        truncated = False
        if usage_ok:
            try:
                async for chunk in self._llm.compose_stream(
                    text, profile, _as_displayed(results), prefix, knowledge
                ):
                    safe_chunk = mask_pii(chunk)
                    if len(answer) + len(safe_chunk) > self._settings.output_max_chars:
                        remaining = self._settings.output_max_chars - len(answer)
                        if remaining > 0:
                            safe_chunk = safe_chunk[:remaining]
                        truncated = True
                    if safe_chunk:
                        generated += safe_chunk
                        answer += safe_chunk
                        await _emit(config, "delta", {"text": safe_chunk})
                    if truncated:
                        break
            except Exception as exc:  # noqa: BLE001
                _log_llm_fallback("compose", exc, state)
                errors.append(f"compose fallback: {exc.__class__.__name__}")
        if not generated:
            generated = _fallback_answer(results, profile, prefix=prefix, docs=docs)
            await _stream_text(config, generated)
            answer += generated
        answer, _ = guard_output(answer, self._settings.output_max_chars)
        usage.input += max(1, len(json.dumps(results, ensure_ascii=False)) // 4)
        usage.output += max(1, len(answer) // 4)
        update: dict[str, Any] = {
            "messages": [AIMessage(content=answer)],
            "llm_call_count": _int(state, "llm_call_count") + (1 if usage_ok else 0),
            "token_usage": _add_usage(state, usage),
            "errors": errors,
        }
        if any(result.get("tool") == "search_shops" for result in results):
            update["last_shops"] = followup.in_reading_order(state.get("last_shops") or [], answer)
        return update


def _as_displayed(results: list[dict[str, Any]]) -> list[dict[str, Any]]:
    """只把卡片上展示的店交给模型，避免文字里推荐了用户在列表中找不到的店。"""
    displayed = []
    for result in results:
        data = result.get("data")
        if result.get("tool") == "search_shops" and isinstance(data, dict) and data.get("items"):
            result = {**result, "data": {**data, "items": data["items"][: followup.SHOWN_SHOPS]}}
        displayed.append(result)
    return displayed


def _log_llm_fallback(stage: str, exc: Exception, state: AgentState) -> None:
    """降级不影响回答，但必须留痕，否则模型全挂时也看不出来。"""
    logger.warning(
        "llm_fallback",
        stage=stage,
        error=exc.__class__.__name__,
        detail=str(exc)[:200],
        trace_id=state.get("trace_id"),
    )


def route_after_guard(state: AgentState) -> str:
    return "route_intent" if state.get("intent") else "load_context"


def route_after_followup(state: AgentState) -> str:
    return "answer_direct" if state.get("clarification") else "route_intent"


def route_after_intent(state: AgentState) -> str:
    parsed = _intent(state)
    intent = parsed.intent
    slots = parsed.slots
    if intent == Intent.KNOWLEDGE:
        return "retrieve_knowledge"
    if intent in _DIRECT_INTENTS:
        return "answer_direct"
    if (intent == Intent.COUPON and slots.action == "claim") or (
        intent == Intent.ORDER and slots.action == "seckill"
    ):
        return "prepare_write"
    if intent == Intent.ORDER and slots.action == "order_result" and slots.request_id:
        return "plan_tools"
    if intent == Intent.ORDER:
        return "answer_direct"
    return "plan_tools"


def route_after_prepare_write(state: AgentState) -> str:
    return "confirm_write" if state.get("pending_action") else "compose"


def route_after_confirm(state: AgentState) -> str:
    if state.get("write_approved") is True:
        return "execute_write"
    if state.get("write_approved") is False:
        return "answer_rejected"
    return "compose"


def route_after_grade(state: AgentState) -> str:
    if state.get("need_replan") and not state.get("budget_exceeded"):
        return "plan_tools"
    return "compose"


def _apply_profile_ranking(result: ToolResult, profile: dict[str, Any]) -> ToolResult:
    """M6-04：按用户画像 Top 标签对推荐店铺重排；明确“不吃辣”降低辣类店铺权重。"""
    tags = profile.get("tags") or []
    if not tags or not isinstance(result.data, dict):
        return result
    items = result.data.get("items")
    if not isinstance(items, list) or len(items) <= 1:
        return result

    no_spicy = any(
        isinstance(t, dict) and str(t.get("tag") or "") == "不吃辣" for t in tags
    )

    def pref_score(item: dict[str, Any]) -> tuple[float, float]:
        name = str(item.get("name") or "")
        area = str(item.get("area") or "")
        avg_price = item.get("avgPrice")
        boost = 0.0
        for entry in tags:
            if not isinstance(entry, dict):
                continue
            tag = str(entry.get("tag") or "")
            weight = float(entry.get("weight") or 0.0)
            if not tag or tag == "不吃辣":
                continue
            if tag.startswith("不吃"):
                if tag[2:] in name:
                    boost -= 3.0
                continue
            if tag in name or tag in area:
                boost += weight * 2.0
            elif tag.startswith("人均") and isinstance(avg_price, int | float):
                m = re.search(r"(\d+)", tag)
                if m and avg_price <= int(m.group(1)):
                    boost += weight * 0.5
        if no_spicy and any(k in name for k in _SPICY_KEYWORDS):
            boost -= 3.0
        base_score = float(item.get("score") or 0.0)
        return (boost, base_score)

    ranked = sorted(items, key=pref_score, reverse=True)
    return result.model_copy(update={"data": {**result.data, "items": ranked}})


def _sanitize_profile_tags(raw_tags: list[Any]) -> list[dict[str, Any]]:
    clean: list[dict[str, Any]] = []
    for item in raw_tags:
        if not isinstance(item, dict):
            continue
        tag = mask_pii(str(item.get("tag") or "")).strip()
        if not tag or "****" in tag or len(tag) > 32:
            continue
        clean.append(
            {
                "tag": tag,
                "weight": round(float(item.get("weight") or 0.0), 4),
                "category": item.get("category"),
                "source": item.get("source"),
            }
        )
    return clean


def _pick_voucher(lookup: ToolResult, *, prefer_seckill: bool) -> dict[str, Any] | None:
    if not lookup.ok or not isinstance(lookup.data, dict):
        return None
    items = lookup.data.get("items") or []
    if not isinstance(items, list) or not items:
        return None
    target_type = 1 if prefer_seckill else 0
    for item in items:
        if isinstance(item, dict) and item.get("type") == target_type:
            return item
    return items[0] if isinstance(items[0], dict) else None


async def _emit_read_cards(sink: Any, name: str, result: ToolResult) -> None:
    if not result.ok or not isinstance(result.data, dict):
        return
    if name == "search_shops" and result.data.get("items"):
        await sink.emit(
            "card",
            {
                "cardType": "shop_list",
                "payload": {
                    "items": result.data["items"][: followup.SHOWN_SHOPS],
                    "total": result.data.get("total", len(result.data["items"])),
                },
            },
        )
    elif name == "get_shop_detail" and result.data.get("shopId"):
        await sink.emit(
            "card",
            {
                "cardType": "shop_list",
                "payload": {"items": [result.data], "total": 1},
            },
        )
        vouchers = result.data.get("vouchers") or []
        if vouchers:
            await sink.emit(
                "card",
                {
                    "cardType": "voucher_list",
                    "payload": {"items": vouchers[:5], "total": len(vouchers)},
                },
            )
    elif name == "list_vouchers" and result.data.get("items"):
        await sink.emit(
            "card",
            {
                "cardType": "voucher_list",
                "payload": {
                    "items": result.data["items"][:5],
                    "total": result.data.get("total", len(result.data["items"])),
                },
            },
        )
    elif name == "get_order_result":
        await sink.emit("card", {"cardType": "order_status", "payload": result.data})


async def _emit_write_card(
    sink: Any, tool_name: str, result: ToolResult, details: dict[str, Any]
) -> None:
    data = result.data if isinstance(result.data, dict) else {}
    if tool_name == "claim_voucher":
        await sink.emit(
            "card",
            {
                "cardType": "voucher_result",
                "payload": {
                    "ok": result.ok,
                    "code": result.code,
                    "message": result.message,
                    "voucherId": details.get("voucherId") or data.get("voucherId"),
                    "title": details.get("title"),
                    "status": data.get("status") or ("CLAIMED" if result.ok else result.code),
                },
            },
        )
    elif tool_name == "seckill_voucher":
        await sink.emit(
            "card",
            {
                "cardType": "order_status",
                "payload": {
                    "ok": result.ok,
                    "code": result.code,
                    "message": result.message,
                    "voucherId": details.get("voucherId"),
                    "title": details.get("title"),
                    "requestId": data.get("requestId"),
                    "status": data.get("status") or ("QUEUED" if result.ok else "FAILED"),
                    "statusText": data.get("statusText") or result.message,
                },
            },
        )


def _validated_read_calls(registry: ToolRegistry, plan: PlanResult) -> list[dict[str, Any]]:
    calls: list[dict[str, Any]] = []
    for call in plan.calls:
        model, _ = registry.validate(call.name, call.arguments)
        if model is not None:
            calls.append({"name": call.name, "arguments": model.model_dump(mode="json")})
    return calls


def _intent(state: AgentState) -> IntentResult:
    raw = state.get("intent") or {}
    if not raw:
        return IntentResult(intent=Intent.SEARCH)
    return IntentResult.model_validate(raw)


def _grounded_arguments(
    name: str, arguments: dict[str, Any], state: AgentState
) -> dict[str, Any] | None:
    """模型规划的参数必须有出处：编号只能来自用户原话或刚展示过的列表，否则丢弃。"""
    slots = _intent(state).slots
    if name == "search_shops":
        # 模型不知道分类编号和用户坐标，填了也是编的
        return {**arguments, "type_id": None, "x": None, "y": None}
    if name == "update_preference":
        return {**arguments, "tags": slots.preference_tags} if slots.preference_tags else None
    shops = {slots.shop_id, *(shop["shopId"] for shop in state.get("last_shops") or [])}
    vouchers = {slots.voucher_id, *(item["voucherId"] for item in state.get("last_vouchers") or [])}
    if arguments.get("shop_id") is not None and arguments["shop_id"] not in shops:
        return None
    if arguments.get("voucher_id") is not None and arguments["voucher_id"] not in vouchers:
        return None
    if name == "get_order_result" and arguments.get("request_id") != slots.request_id:
        return None
    return arguments


def _second_step(intent: IntentResult, results: list[dict[str, Any]]) -> list[dict[str, Any]]:
    """“海底捞几点营业”：先按店名搜到唯一的店，再查详情或优惠券。搜到多家就先列出来。"""
    target = {Intent.DETAIL: "get_shop_detail", Intent.COUPON: "list_vouchers"}.get(intent.intent)
    keyword = intent.slots.keyword
    if target is None or not keyword or any(item.get("tool") == target for item in results):
        return []
    shops = [
        shop
        for item in results
        if item.get("tool") == "search_shops" and item.get("ok")
        for shop in followup.shops_from_result(item.get("data"))
        if keyword in shop["name"]
    ]
    return [{"name": target, "arguments": {"shop_id": shops[0]["shopId"]}}] if len(shops) == 1 else []


def _drop_excluded(result: ToolResult, excluded: list[str]) -> ToolResult:
    if not isinstance(result.data, dict) or not isinstance(result.data.get("items"), list):
        return result
    items = result.data["items"]
    kept = [item for item in items if not any(term in str(item.get("name") or "") for term in excluded)]
    data = {**result.data, "items": kept, "total": len(kept)}
    return result.model_copy(update={"data": data})


def _int(state: AgentState, key: str) -> int:
    value = state.get(key, 0)  # type: ignore[arg-type]
    return int(value or 0)


def _add_usage(state: AgentState, usage: TokenUsage) -> dict[str, int]:
    current = state.get("token_usage") or {}
    return {
        "input": int(current.get("input", 0)) + usage.input,
        "output": int(current.get("output", 0)) + usage.output,
    }


def _search_memory(result: IntentResult) -> dict[str, Any]:
    """记住这次的搜索条件，供下一轮“那100以内的呢”“换一批”使用。"""
    slots = result.slots
    if result.intent not in (Intent.RECOMMEND, Intent.SEARCH) or slots.action:
        return {}
    return {
        "last_search": {
            "keyword": slots.keyword,
            "max_avg_price": slots.max_avg_price,
            "page": slots.page,
        }
    }


def _result_memory(results: list[ToolResult]) -> dict[str, Any]:
    """记住刚展示给用户的店铺和券，供下一轮“第一家”“它”“这张券”使用。"""
    memory: dict[str, Any] = {}
    for result in results:
        if not result.ok or not isinstance(result.data, dict):
            continue
        if result.tool == "search_shops":
            shops = followup.shops_from_result(result.data)
            memory["last_shops"] = shops
            memory["focus_shop"] = shops[0] if len(shops) == 1 else None
            memory["last_vouchers"] = []
        elif result.tool == "get_shop_detail":
            memory["focus_shop"] = followup.shop_ref(result.data)
            memory["last_vouchers"] = followup.vouchers_from_items(result.data.get("vouchers"))
        elif result.tool == "list_vouchers":
            memory["last_vouchers"] = followup.vouchers_from_items(result.data.get("items"))
    return memory


def _question(state: AgentState) -> str:
    return str(state.get("question") or "") or _last_user_text(state)


def _last_user_text(state: AgentState) -> str:
    for message in reversed(state.get("messages") or []):
        if getattr(message, "type", "") in ("human", "user"):
            content = message.content
            if isinstance(content, str):
                return content
            return json.dumps(content, ensure_ascii=False)
    return ""


def _tool_context(
    state: AgentState,
    config: RunnableConfig | None = None,
    *,
    confirmed_at: str | None = None,
) -> ToolContext:
    cfg = (config.get("configurable") or {}) if config else {}
    token = str(cfg.get("delegation_token") or "")
    # 恢复写操作时优先使用当前 /chat/resume 请求的 trace_id，避免沿用挂起前的旧 trace_id
    active_trace_id = str(cfg.get("trace_id") or state.get("trace_id") or "")
    return ToolContext(
        user_id=int(state.get("user_id") or 0),
        session_id=str(state.get("session_id") or ""),
        trace_id=active_trace_id,
        delegation_token=token,
        confirmed_at=confirmed_at,
    )


def _sink(config: RunnableConfig | None):
    if not config:
        return None
    return (config.get("configurable") or {}).get("sink")


async def _emit(config: RunnableConfig | None, event: str, data: dict[str, Any]) -> None:
    sink = _sink(config)
    if sink:
        await sink.emit(event, data)


async def _stream_text(config: RunnableConfig | None, text: str) -> None:
    for sentence in _SENTENCE.split(text):
        if sentence:
            await _emit(config, "delta", {"text": mask_pii(sentence)})


def _summarize(args: dict[str, Any]) -> str:
    text = json.dumps(args, ensure_ascii=False)
    return text[:120]


def _has_data(result: dict[str, Any]) -> bool:
    if not result.get("ok"):
        return False
    data = result.get("data")
    if isinstance(data, dict):
        items = data.get("items")
        if isinstance(items, list):
            return len(items) > 0
        return bool(data)
    return bool(data)


def _grounded_prefix(results: list[dict[str, Any]], relaxed_price: int | None = None) -> str:
    for result in results:
        tool = result.get("tool")
        ok = bool(result.get("ok"))
        data = result.get("data")
        if tool == "claim_voucher":
            return "优惠券已领取成功。" if ok else "这次领券没有成功。"
        if tool == "seckill_voucher":
            return "秒杀请求已进入排队。" if ok else "这次秒杀未能受理。"
        if tool == "get_order_result":
            return "已查到秒杀排队结果。" if ok else "没有查到该秒杀请求。"
        if tool == "update_preference":
            return "已更新你的个人偏好。" if ok else "暂时未能更新偏好。"
        if not ok or not isinstance(data, dict):
            continue
        if tool == "search_shops" and data.get("items"):
            total = data.get("total") or len(data["items"])
            if relaxed_price is not None:
                return f"没有找到人均 {relaxed_price} 元以内的，放宽预算后找到 {total} 家店。"
            return f"我按当前条件找到 {total} 家店。"
        if tool == "get_shop_detail":
            return f"{data.get('name') or '这家店'} 的信息如下。"
        if tool == "list_vouchers" and data.get("items"):
            return f"查到 {len(data['items'])} 张券。"
    return "这次没查到明确结果。"


def _knowledge_prefix(docs: list[dict[str, Any]]) -> str:
    if not docs:
        return ""
    # 此时还不知道资料里有没有答案，开场白不能先承诺“找到了”
    return KNOWLEDGE_PREFIX


def _fallback_answer(
    results: list[dict[str, Any]],
    profile: dict[str, Any],
    prefix: str = "",
    docs: list[dict[str, Any]] | None = None,
) -> str:
    if docs:
        payload = docs[0].get("payload") or {}
        text = " ".join(str(payload.get("text") or "").split())
        excerpt = text[:160] + ("…" if len(text) > 160 else "")
        title = payload.get("title") or "相关资料"
        lead = "其中提到：" if prefix else f"根据{title}："
        return f"{lead}{excerpt} [1]。"
    for result in results:
        tool = result.get("tool")
        ok = bool(result.get("ok"))
        data = result.get("data")
        msg = str(result.get("message") or "")
        if tool == "claim_voucher":
            if ok:
                return "可在卡包查看已领取的优惠券。"
            return f"原因：{msg or result.get('code')}，可以看看其他可用券。"
        if tool == "seckill_voucher":
            req_id = data.get("requestId") if isinstance(data, dict) else ""
            return (
                f"请求单号 {req_id}，请稍候查看结果卡片。"
                if ok
                else f"原因：{msg or result.get('code')}，可以看看同店其他优惠。"
            )
        if tool == "get_order_result" and ok and isinstance(data, dict):
            return f"当前状态：{data.get('statusText') or data.get('status')}。"
        if not ok or not isinstance(data, dict):
            continue
        if tool == "search_shops" and data.get("items"):
            items = data["items"][:3]
            parts = []
            for item in items:
                name = item.get("name") or "未命名店铺"
                score = item.get("score")
                price = item.get("avgPrice")
                extras = [str(score)] if score is not None else []
                extras.append(f"人均 {price} 元" if price is not None else "")
                parts.append(
                    name + ("（" + "，".join(filter(None, extras)) + "）" if extras else "")
                )
            if prefix:
                return "其中：" + "；".join(parts) + "。"
            return "找到这些符合条件的店：" + "；".join(parts) + "。"
        if tool == "get_shop_detail":
            if prefix:
                return (
                    f"评分 {data.get('score', '未知')}，地址 {data.get('address', '未知')}，"
                    f"营业时间 {data.get('openHours', '未知')}。"
                )
            return (
                f"{data.get('name', '这家店')}，评分 {data.get('score', '未知')}，"
                f"地址 {data.get('address', '未知')}，营业时间 {data.get('openHours', '未知')}。"
            )
        if tool == "list_vouchers" and data.get("items"):
            titles = "；".join(str(item.get("title") or "优惠券") for item in data["items"][:3])
            return f"可用券：{titles}。"
    if prefix:
        return "可以补充位置或放宽预算，我再找一次。"
    if profile.get("tags"):
        return "暂时没查到明确结果；可以补充位置或人均预算，我再按你的口味偏好找一次。"
    return "没查到符合条件的店。可以告诉我大概位置、想吃什么和人均预算。"
