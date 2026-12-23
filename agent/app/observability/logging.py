"""结构化日志与 traceId 中间件。

traceId 规则与 Java 侧保持一致：
- 透传合法的 X-Trace-Id（8–64 位安全字符）；
- 缺失或非法时本地生成 32 位十六进制；
- 所有日志通过 structlog 的 contextvars 自动带上 trace_id。
"""

from __future__ import annotations

import logging
import re
import sys
import time
import uuid

import structlog
from starlette.middleware.base import BaseHTTPMiddleware
from starlette.requests import Request

from .metrics import get_metrics

TRACE_HEADER = "X-Trace-Id"
_SAFE_TRACE_ID = re.compile(r"^[A-Za-z0-9._-]{8,64}$")
_logger = structlog.get_logger("http")


def resolve_trace_id(incoming: str | None) -> str:
    """规范化 traceId，非法值一律丢弃并重新生成。"""
    if incoming:
        candidate = incoming.strip()
        if _SAFE_TRACE_ID.match(candidate):
            return candidate
    return uuid.uuid4().hex


def configure_logging(level: str = "INFO") -> None:
    logging.basicConfig(
        format="%(message)s",
        stream=sys.stdout,
        level=getattr(logging, level.upper(), logging.INFO),
    )
    # M7-07：屏蔽 httpx/httpcore 每条请求同步 INFO 日志噪音，降低高并发 I/O 开销
    logging.getLogger("httpx").setLevel(logging.WARNING)
    logging.getLogger("httpcore").setLevel(logging.WARNING)
    structlog.configure(
        processors=[
            structlog.contextvars.merge_contextvars,
            structlog.processors.add_log_level,
            structlog.processors.TimeStamper(fmt="iso", utc=True),
            structlog.processors.StackInfoRenderer(),
            structlog.processors.format_exc_info,
            structlog.processors.JSONRenderer(ensure_ascii=False),
        ],
        wrapper_class=structlog.make_filtering_bound_logger(getattr(logging, level.upper(), logging.INFO)),
        logger_factory=structlog.PrintLoggerFactory(),
        cache_logger_on_first_use=True,
    )


class TraceIdMiddleware(BaseHTTPMiddleware):
    """读取/生成 traceId，写入日志上下文并回写响应头。"""

    async def dispatch(self, request: Request, call_next):
        trace_id = resolve_trace_id(request.headers.get(TRACE_HEADER))
        structlog.contextvars.clear_contextvars()
        structlog.contextvars.bind_contextvars(trace_id=trace_id)
        request.state.trace_id = trace_id

        started = time.perf_counter()
        response = await call_next(request)
        duration_ms = round((time.perf_counter() - started) * 1000, 1)
        get_metrics().record_http(
            request.method,
            request.url.path,
            response.status_code,
            duration_ms,
            trace_id=trace_id,
        )
        _logger.info(
            "http_request",
            method=request.method,
            path=request.url.path,
            status=response.status_code,
            duration_ms=duration_ms,
        )
        response.headers[TRACE_HEADER] = trace_id
        return response
