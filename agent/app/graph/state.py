"""LangGraph 状态定义（M4-07）。

状态必须可被 MemorySaver 序列化，因此这里只放 dict/list/str/int，
Pydantic 模型在节点边界转换成 dict。
"""

from __future__ import annotations

from typing import Annotated, Any, TypedDict

from langchain_core.messages import AnyMessage
from langgraph.graph.message import add_messages


class AgentState(TypedDict, total=False):
    messages: Annotated[list[AnyMessage], add_messages]
    # 本轮实际处理的问题：追问会被改写成完整的一句话，见 followup.py
    question: str
    clarification: str
    # 以下五项跨轮保留（由 checkpointer 按会话保存），initial_state 不能重置它们
    last_shops: list[dict[str, Any]]
    last_vouchers: list[dict[str, Any]]
    focus_shop: dict[str, Any] | None
    last_search: dict[str, Any] | None
    asked_question: str
    summary: str
    profile: dict[str, Any]
    intent: dict[str, Any]
    # 规则能解释整句话时为 True，此时规划也走规则；否则规划交给 LLM
    rule_routed: bool
    slots: dict[str, Any]
    plan: list[dict[str, Any]]
    tool_results: list[dict[str, Any]]
    retrieved_docs: list[dict[str, Any]]
    retrieved_context: str
    citations: list[dict[str, Any]]
    pending_action: dict[str, Any] | None
    write_approved: bool | None
    confirmed_at: str | None
    step_count: int
    tool_call_count: int
    llm_call_count: int
    token_usage: dict[str, int]
    errors: list[str]
    trace_id: str
    user_id: int
    session_id: str
    grade_retry: int
    need_replan: bool
    # 第一步只查到店铺时，下一步要继续查的详情/优惠券
    next_calls: list[dict[str, Any]]
    # 按预算没查到、放宽后重查时，记住用户原来的预算
    relaxed_price: int | None
    budget_exceeded: bool


def initial_state(
    message: str,
    user_id: int,
    session_id: str,
    trace_id: str,
) -> AgentState:
    from langchain_core.messages import HumanMessage

    return AgentState(
        messages=[HumanMessage(content=message)],
        question=message,
        clarification="",
        summary="",
        profile={},
        intent={},
        rule_routed=False,
        slots={},
        plan=[],
        tool_results=[],
        retrieved_docs=[],
        retrieved_context="",
        citations=[],
        pending_action=None,
        write_approved=None,
        confirmed_at=None,
        step_count=0,
        tool_call_count=0,
        llm_call_count=0,
        token_usage={"input": 0, "output": 0},
        errors=[],
        trace_id=trace_id,
        user_id=user_id,
        session_id=session_id,
        grade_retry=0,
        need_replan=False,
        next_calls=[],
        relaxed_price=None,
        budget_exceeded=False,
    )
