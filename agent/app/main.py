"""FastAPI 入口：对话、内部健康检查、traceId 与异常映射。"""

from __future__ import annotations

from contextlib import asynccontextmanager

import httpx
import structlog
from fastapi import FastAPI, Query, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse, PlainTextResponse
from pydantic import ValidationError

from .api import chat_router, hmac_error_response, internal_router
from .clients.java_client import JavaToolClient
from .clients.llm import create_llm_provider
from .config import Settings, get_settings
from .observability.logging import TraceIdMiddleware, configure_logging
from .observability.metrics import get_metrics
from .rag.service import RagService
from .security.hmac import HmacError, HmacVerifier
from .services.chat_service import ChatService

logger = structlog.get_logger(__name__)


def create_app(settings: Settings | None = None, chat_service: ChatService | None = None) -> FastAPI:
    settings = settings or get_settings()
    configure_logging(settings.log_level)

    service = chat_service
    owns_service = service is None
    rag = None
    if service is None:
        provider = create_llm_provider(settings)
        client = JavaToolClient(
            base_url=settings.java_base_url,
            connect_timeout_ms=settings.java_connect_timeout_ms,
            read_timeout_ms=settings.java_read_timeout_ms,
            max_retries=settings.java_max_retries,
            max_connections=settings.java_max_connections,
            max_keepalive_connections=settings.java_max_keepalive_connections,
        )
        rag = RagService(settings, client)
        service = ChatService(settings, provider, client, rag=rag)

    verifier = HmacVerifier(
        settings.agent_internal_token,
        max_skew_seconds=settings.internal_max_skew_seconds,
        nonce_ttl_seconds=settings.nonce_cache_ttl_seconds,
        redis_url=settings.hmac_nonce_redis_url,
    )

    @asynccontextmanager
    async def lifespan(_: FastAPI):
        logger.info(
            "agent_started",
            service=settings.app_name,
            env=settings.env,
            llm_mode=settings.llm_mode,
            checkpoint=settings.checkpoint_backend,
            internal_auth="on" if settings.agent_internal_token else "missing",
        )
        if not settings.agent_internal_token:
            logger.warning("agent_internal_token_missing", detail="Java → Python 调用会被 503 拒绝")
        if rag is not None and settings.rag_enabled:
            try:
                await rag.start()
                logger.info(
                    "rag_started",
                    embedding=rag.embedder.stats().get("mode"),
                    rerank=rag.reranker.stats().get("mode"),
                    collection=settings.qdrant_collection,
                    qdrant_mode=settings.qdrant_mode,
                )
            except Exception as exc:  # noqa: BLE001 - 向量库不可用时进入只读降级
                logger.warning("rag_start_failed", error=exc.__class__.__name__, detail=str(exc)[:200])
        yield
        if owns_service and service is not None:
            await service.aclose()

    app = FastAPI(
        title="城觅 Agent",
        version="0.1.0",
        docs_url=None if settings.env == "prod" else "/docs",
        redoc_url=None,
        lifespan=lifespan,
    )
    app.state.settings = settings
    app.state.chat_service = service
    app.state.rag_service = rag
    app.state.hmac_verifier = verifier

    app.add_middleware(TraceIdMiddleware)
    app.include_router(chat_router)
    app.include_router(internal_router)

    @app.exception_handler(HmacError)
    async def _hmac_error(_: Request, exc: HmacError):
        return hmac_error_response(exc)

    @app.exception_handler(RequestValidationError)
    async def _validation_error(_: Request, exc: RequestValidationError):
        errors = exc.errors()
        first = errors[0] if errors else {}
        message = first.get("msg", "参数不合法")
        field = ".".join(str(part) for part in first.get("loc", []))
        return JSONResponse(
            status_code=400,
            content={"code": "INVALID_ARGUMENT", "message": f"{field}: {message}" if field else message},
        )

    @app.exception_handler(ValidationError)
    async def _pydantic_error(_: Request, exc: ValidationError):
        errors = exc.errors()
        first = errors[0] if errors else {}
        message = first.get("msg", "参数不合法")
        field = ".".join(str(part) for part in first.get("loc", []))
        return JSONResponse(
            status_code=400,
            content={"code": "INVALID_ARGUMENT", "message": f"{field}: {message}" if field else message},
        )

    _java_health_cache: dict[str, object] = {"ts": 0.0, "status": "unknown"}

    @app.get("/health")
    async def health(shallow: bool = Query(default=False)) -> dict:
        import time

        if shallow:
            return {
                "status": "ok",
                "service": settings.app_name,
                "env": settings.env,
                "llmMode": settings.llm_mode,
                "checkpoint": getattr(service, "checkpoint_backend", settings.checkpoint_backend),
                "hmacNonceBackend": verifier.nonce_backend,
            }
        now = time.monotonic()
        if now - float(_java_health_cache["ts"]) < 5.0 and _java_health_cache["status"] != "unknown":
            java_status = str(_java_health_cache["status"])
        else:
            java_status = "unknown"
            try:
                async with httpx.AsyncClient(timeout=0.5, trust_env=False) as client:
                    response = await client.get(f"{settings.java_base_url}/actuator/health")
                    java_status = "up" if response.status_code == 200 else f"http_{response.status_code}"
            except httpx.HTTPError:
                java_status = "down"
            _java_health_cache["ts"] = now
            _java_health_cache["status"] = java_status
        return {
            "status": "ok" if java_status == "up" else "degraded",
            "service": settings.app_name,
            "env": settings.env,
            "llmMode": settings.llm_mode,
            "checkpoint": getattr(service, "checkpoint_backend", settings.checkpoint_backend),
            "hmacNonceBackend": verifier.nonce_backend,
            "dependencies": {"java": java_status},
        }

    @app.get("/metrics")
    async def metrics(format: str = Query(default="json")):
        collector = get_metrics()
        if format.lower() == "prometheus":
            return PlainTextResponse(
                collector.to_prometheus(),
                media_type="text/plain; version=0.0.4; charset=utf-8",
            )
        return collector.snapshot()

    return app


app = create_app()
