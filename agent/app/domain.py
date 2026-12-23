"""跨层共享的数据模型：意图、计划、工具结果、SSE 事件。"""

from __future__ import annotations

from enum import StrEnum
from typing import Any, Literal

from pydantic import BaseModel, Field


class Intent(StrEnum):
    RECOMMEND = "RECOMMEND"
    SEARCH = "SEARCH"
    DETAIL = "DETAIL"
    COUPON = "COUPON"
    ORDER = "ORDER"
    KNOWLEDGE = "KNOWLEDGE"
    CHITCHAT = "CHITCHAT"
    OUT_OF_SCOPE = "OUT_OF_SCOPE"


class Slots(BaseModel):
    """从问题中抽取的槽位；全部可选，缺失时工具侧按默认值处理。"""

    keyword: str | None = None
    type_id: int | None = None
    max_avg_price: int | None = Field(default=None, ge=0)
    shop_id: int | None = Field(default=None, gt=0)
    voucher_id: int | None = Field(default=None, gt=0)
    request_id: str | None = None
    action: str | None = None
    preference_tags: list[str] = Field(default_factory=list)
    # 用户明确不要的品类，如“不喜欢吃火锅，推荐点别的”
    exclude_keywords: list[str] = Field(default_factory=list)
    x: float | None = Field(default=None, ge=-180, le=180)
    y: float | None = Field(default=None, ge=-90, le=90)
    page: int = Field(default=1, ge=1)


class IntentResult(BaseModel):
    intent: Intent
    slots: Slots = Field(default_factory=Slots)
    confidence: float = Field(default=0.0, ge=0.0, le=1.0)
    reason: str | None = None


class ToolCall(BaseModel):
    name: str
    arguments: dict[str, Any] = Field(default_factory=dict)


class PlanResult(BaseModel):
    calls: list[ToolCall] = Field(default_factory=list)
    reason: str | None = None


class ToolResult(BaseModel):
    tool: str
    ok: bool
    code: str = "OK"
    message: str = ""
    data: Any = None
    latency_ms: int = 0
    retryable: bool = False
    arguments: dict[str, Any] = Field(default_factory=dict)


class AgentEvent(BaseModel):
    event: Literal[
        "meta", "delta", "tool_start", "tool_end", "card", "sources", "need_confirm", "done", "error"
    ]
    data: dict[str, Any] = Field(default_factory=dict)


class TokenUsage(BaseModel):
    input: int = 0
    output: int = 0
    estimated: bool = True

    def add(self, other: TokenUsage) -> TokenUsage:
        return TokenUsage(
            input=self.input + other.input,
            output=self.output + other.output,
            estimated=self.estimated and other.estimated,
        )

    @property
    def total(self) -> int:
        return self.input + self.output


class ChatMeta(BaseModel):
    trace_id: str
    session_id: str
    user_id: int
    message_id: str
