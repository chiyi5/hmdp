"""对话与恢复接口的请求模型。"""

from __future__ import annotations

from pydantic import BaseModel, Field, field_validator


class Location(BaseModel):
    x: float = Field(ge=-180, le=180)
    y: float = Field(ge=-90, le=90)


class ChatRequest(BaseModel):
    userId: int = Field(gt=0)
    sessionId: str = Field(min_length=1, max_length=64)
    message: str = Field(min_length=1, max_length=2000)
    traceId: str | None = Field(default=None, max_length=64)
    location: Location | None = None
    clientMessageId: str | None = Field(default=None, max_length=64)
    delegationToken: str = Field(min_length=10)

    @field_validator("message")
    @classmethod
    def _strip_message(cls, value: str) -> str:
        stripped = value.strip()
        if not stripped:
            raise ValueError("message 不能为空")
        return stripped


class ResumeRequest(BaseModel):
    userId: int = Field(gt=0)
    sessionId: str = Field(min_length=1, max_length=64)
    actionId: str = Field(min_length=1, max_length=64)
    approved: bool
    confirmedAt: str | None = Field(default=None, max_length=64)
    traceId: str | None = Field(default=None, max_length=64)
    delegationToken: str = Field(min_length=10)
