"""对话入口：/v1/chat/stream 与 /v1/chat/resume（M4-13 的 Python 侧）。"""

from __future__ import annotations

import json
from collections.abc import AsyncIterator

import structlog
from fastapi import APIRouter, Request
from fastapi.responses import JSONResponse, StreamingResponse

from ..domain import AgentEvent
from ..security.hmac import HmacError, HmacVerifier
from ..services.chat_service import ChatService
from .schemas import ChatRequest, ResumeRequest

logger = structlog.get_logger(__name__)
router = APIRouter(prefix="/v1", tags=["chat"])


def _verifier(request: Request) -> HmacVerifier:
    return request.app.state.hmac_verifier


async def _read_and_verify(request: Request) -> bytes:
    body = await request.body()
    headers = {key.lower(): value for key, value in request.headers.items()}
    _verifier(request).verify(request.method, request.url.path, body, headers)
    return body


def _sse(event: AgentEvent) -> str:
    payload = json.dumps(event.data, ensure_ascii=False, separators=(",", ":"))
    return f"event: {event.event}\ndata: {payload}\n\n"


@router.post("/chat/stream")
async def chat_stream(request: Request) -> StreamingResponse:
    body = await _read_and_verify(request)
    payload = ChatRequest.model_validate_json(body)
    service: ChatService = request.app.state.chat_service
    trace_id = getattr(request.state, "trace_id", None) or payload.traceId or ""

    async def generator() -> AsyncIterator[str]:
        try:
            async for event in service.stream(
                user_id=payload.userId,
                session_id=payload.sessionId,
                message=payload.message,
                trace_id=trace_id,
                delegation_token=payload.delegationToken,
                client_message_id=payload.clientMessageId,
            ):
                yield _sse(event)
        except HmacError as exc:
            yield _sse(AgentEvent(event="error", data={"code": exc.code, "message": exc.message}))
        except Exception as exc:  # noqa: BLE001
            logger.error("chat_stream_failed", trace_id=trace_id, error=exc.__class__.__name__)
            yield _sse(
                AgentEvent(
                    event="error",
                    data={"code": "AGENT_INTERNAL_ERROR", "message": "助手暂时不可用", "retryable": True},
                )
            )

    return StreamingResponse(
        generator(),
        media_type="text/event-stream",
        headers={
            "Cache-Control": "no-cache",
            "Connection": "keep-alive",
            "X-Accel-Buffering": "no",
        },
    )


@router.post("/chat/resume")
async def chat_resume(request: Request) -> StreamingResponse:
    body = await _read_and_verify(request)
    payload = ResumeRequest.model_validate_json(body)
    service: ChatService = request.app.state.chat_service
    trace_id = getattr(request.state, "trace_id", None) or payload.traceId or ""

    async def generator() -> AsyncIterator[str]:
        try:
            async for event in service.resume(
                user_id=payload.userId,
                session_id=payload.sessionId,
                action_id=payload.actionId,
                approved=payload.approved,
                trace_id=trace_id,
                delegation_token=payload.delegationToken,
                confirmed_at=payload.confirmedAt,
            ):
                yield _sse(event)
        except HmacError as exc:
            yield _sse(AgentEvent(event="error", data={"code": exc.code, "message": exc.message}))
        except Exception as exc:  # noqa: BLE001
            logger.error("chat_resume_failed", trace_id=trace_id, error=exc.__class__.__name__)
            yield _sse(
                AgentEvent(
                    event="error",
                    data={
                        "code": "AGENT_INTERNAL_ERROR",
                        "message": "恢复写操作失败，请稍后重试",
                        "retryable": False,
                    },
                )
            )

    return StreamingResponse(
        generator(),
        media_type="text/event-stream",
        headers={
            "Cache-Control": "no-cache",
            "Connection": "keep-alive",
            "X-Accel-Buffering": "no",
        },
    )


def hmac_error_response(exc: HmacError) -> JSONResponse:
    return JSONResponse(
        status_code=exc.http_status,
        content={"code": exc.code, "message": exc.message},
    )
