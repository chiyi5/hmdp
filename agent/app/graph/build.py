"""StateGraph 组装与编译（M4-07 + M5-10 + M6-07 人工确认中断恢复）。"""

from __future__ import annotations

from typing import Any

from langgraph.checkpoint.memory import MemorySaver
from langgraph.graph import END, StateGraph

from .nodes import (
    AgentNodes,
    route_after_confirm,
    route_after_followup,
    route_after_grade,
    route_after_guard,
    route_after_intent,
    route_after_prepare_write,
)
from .state import AgentState


def build_graph(nodes: AgentNodes, checkpointer: Any | None = None):
    builder = StateGraph(AgentState)
    builder.add_node("guard_input", nodes.guard_input)
    builder.add_node("load_context", nodes.load_context)
    builder.add_node("resolve_followup", nodes.resolve_followup)
    builder.add_node("route_intent", nodes.route_intent)
    builder.add_node("answer_direct", nodes.answer_direct)
    builder.add_node("retrieve_knowledge", nodes.retrieve_knowledge)
    builder.add_node("prepare_write", nodes.prepare_write)
    builder.add_node("confirm_write", nodes.confirm_write)
    builder.add_node("execute_write", nodes.execute_write)
    builder.add_node("answer_rejected", nodes.answer_rejected)
    builder.add_node("plan_tools", nodes.plan)
    builder.add_node("execute_tools", nodes.execute_tools)
    builder.add_node("grade", nodes.grade)
    builder.add_node("compose", nodes.compose)

    builder.set_entry_point("guard_input")
    builder.add_conditional_edges(
        "guard_input",
        route_after_guard,
        {"route_intent": "route_intent", "load_context": "load_context"},
    )
    builder.add_edge("load_context", "resolve_followup")
    builder.add_conditional_edges(
        "resolve_followup",
        route_after_followup,
        {"answer_direct": "answer_direct", "route_intent": "route_intent"},
    )
    builder.add_conditional_edges(
        "route_intent",
        route_after_intent,
        {
            "answer_direct": "answer_direct",
            "retrieve_knowledge": "retrieve_knowledge",
            "prepare_write": "prepare_write",
            "plan_tools": "plan_tools",
        },
    )
    builder.add_edge("retrieve_knowledge", "compose")
    builder.add_conditional_edges(
        "prepare_write",
        route_after_prepare_write,
        {"confirm_write": "confirm_write", "compose": "compose"},
    )
    builder.add_conditional_edges(
        "confirm_write",
        route_after_confirm,
        {
            "execute_write": "execute_write",
            "answer_rejected": "answer_rejected",
            "compose": "compose",
        },
    )
    builder.add_edge("execute_write", "compose")
    builder.add_edge("answer_rejected", END)
    builder.add_edge("plan_tools", "execute_tools")
    builder.add_edge("execute_tools", "grade")
    builder.add_conditional_edges(
        "grade",
        route_after_grade,
        {"plan_tools": "plan_tools", "compose": "compose"},
    )
    builder.add_edge("answer_direct", END)
    builder.add_edge("compose", END)

    return builder.compile(checkpointer=checkpointer or MemorySaver())
