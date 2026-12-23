"""内部接口：依赖健康检查与 RAG 同步/重建（M5-11 / M5-12）。

POST 接口沿用 Java → Python 的 HMAC 签名；body 里带 Java 签发的服务令牌，
Python 用它回调 Java 的 M5-02 取数接口与状态回写接口。
GET /internal/rag/stats 只读、不含敏感信息，供验收脚本与排障使用。
"""

from __future__ import annotations

import json

import httpx
import structlog
from fastapi import APIRouter, Request
from fastapi.responses import JSONResponse

from ..security.hmac import HmacError

logger = structlog.get_logger(__name__)
router = APIRouter(prefix="/internal", tags=["internal"])


async def _verify(request: Request) -> dict:
    body = await request.body()
    headers = {key.lower(): value for key, value in request.headers.items()}
    request.app.state.hmac_verifier.verify(request.method, request.url.path, body, headers)
    try:
        payload = json.loads(body or b"{}")
    except json.JSONDecodeError as exc:
        raise HmacError("INVALID_ARGUMENT", "请求体不是合法 JSON", 400) from exc
    if not isinstance(payload, dict):
        raise HmacError("INVALID_ARGUMENT", "请求体必须是 JSON 对象", 400)
    return payload


@router.get("/health")
async def internal_health(request: Request) -> dict:
    settings = request.app.state.settings
    java_status = "unknown"
    try:
        async with httpx.AsyncClient(timeout=0.8, trust_env=False) as client:
            response = await client.get(f"{settings.java_base_url}/actuator/health")
            java_status = "up" if response.status_code == 200 else f"http_{response.status_code}"
    except httpx.HTTPError:
        java_status = "down"
    qdrant_status = "disabled"
    try:
        async with httpx.AsyncClient(timeout=0.8, trust_env=False) as client:
            response = await client.get(f"{settings.qdrant_url}/collections")
            qdrant_status = "up" if response.status_code == 200 else f"http_{response.status_code}"
    except httpx.HTTPError:
        qdrant_status = "down"
    return {
        "status": "ok" if java_status == "up" else "degraded",
        "java": java_status,
        "qdrant": qdrant_status,
        "llmMode": settings.llm_mode,
    }


@router.post("/rag/sync")
async def rag_sync(request: Request) -> JSONResponse:
    try:
        payload = await _verify(request)
        rag = request.app.state.rag_service
        if rag is None:
            return JSONResponse(
                status_code=503,
                content={"code": "RAG_DISABLED", "message": "RAG 未启用"},
            )
        doc_type = str(payload.get("docType") or "")
        source_id = int(payload.get("sourceId") or 0)
        op = str(payload.get("op") or "UPSERT")
        token = str(payload.get("delegationToken") or "")
        trace_id = str(payload.get("traceId") or "")
        if not token:
            return JSONResponse(
                status_code=400,
                content={"code": "INVALID_ARGUMENT", "message": "缺少 delegationToken"},
            )
        result = await rag.sync(doc_type, source_id, op, token, trace_id=trace_id)
        return JSONResponse(status_code=200, content={"status": "ok", **result})
    except HmacError as exc:
        return JSONResponse(
            status_code=exc.http_status, content={"code": exc.code, "message": exc.message}
        )
    except Exception as exc:  # noqa: BLE001 - Java 消费者按 5xx 重试
        logger.error("rag_sync_failed", error=exc.__class__.__name__, detail=str(exc)[:300])
        return JSONResponse(
            status_code=503,
            content={"code": "RAG_SYNC_FAILED", "message": f"索引失败：{exc.__class__.__name__}"},
        )


@router.post("/rag/rebuild")
async def rag_rebuild(request: Request) -> JSONResponse:
    try:
        payload = await _verify(request)
        rag = request.app.state.rag_service
        if rag is None:
            return JSONResponse(
                status_code=503,
                content={"code": "RAG_DISABLED", "message": "RAG 未启用"},
            )
        token = str(payload.get("delegationToken") or "")
        if not token:
            return JSONResponse(
                status_code=400,
                content={"code": "INVALID_ARGUMENT", "message": "缺少 delegationToken"},
            )
        result = await rag.rebuild(token, trace_id=str(payload.get("traceId") or ""))
        return JSONResponse(status_code=200, content={"status": "ok", **result})
    except HmacError as exc:
        return JSONResponse(
            status_code=exc.http_status, content={"code": exc.code, "message": exc.message}
        )
    except Exception as exc:  # noqa: BLE001
        logger.error("rag_rebuild_failed", error=exc.__class__.__name__, detail=str(exc)[:300])
        return JSONResponse(
            status_code=503,
            content={"code": "RAG_REBUILD_FAILED", "message": f"重建失败：{exc.__class__.__name__}"},
        )


@router.post("/rag/query")
async def rag_query(request: Request) -> JSONResponse:
    """M7-04/05：内网 HMAC 保护的纯 RAG 检索接口，用于 50 QPS 检索压测与降级验证。"""
    import time

    try:
        payload = await _verify(request)
        rag = request.app.state.rag_service
        if rag is None:
            return JSONResponse(
                status_code=503,
                content={"code": "RAG_DISABLED", "message": "RAG 未启用"},
            )
        query = str(payload.get("query") or "").strip()
        if not query:
            return JSONResponse(
                status_code=400,
                content={"code": "INVALID_ARGUMENT", "message": "query 不能为空"},
            )
        top_k = int(payload.get("topK") or 6)
        filters = payload.get("filters") if isinstance(payload.get("filters"), dict) else None
        started = time.perf_counter()
        docs = await rag.retriever.retrieve(query, filters=filters, top_k=max(1, min(top_k, 20)))
        latency_ms = round((time.perf_counter() - started) * 1000, 2)
        return JSONResponse(
            status_code=200,
            content={
                "status": "ok",
                "mode": rag.retriever.last_mode,
                "count": len(docs),
                "latencyMs": latency_ms,
                "items": [
                    {
                        "id": d.get("id"),
                        "score": d.get("score"),
                        "source": d.get("source"),
                        "title": (d.get("payload") or {}).get("title"),
                    }
                    for d in docs
                ],
            },
        )
    except HmacError as exc:
        return JSONResponse(
            status_code=exc.http_status, content={"code": exc.code, "message": exc.message}
        )
    except Exception as exc:  # noqa: BLE001
        logger.error("rag_query_failed", error=exc.__class__.__name__, detail=str(exc)[:300])
        return JSONResponse(
            status_code=503,
            content={"code": "RAG_QUERY_FAILED", "message": f"检索失败：{exc.__class__.__name__}"},
        )


@router.get("/rag/stats")
async def rag_stats(request: Request) -> JSONResponse:
    rag = request.app.state.rag_service
    if rag is None:
        return JSONResponse(
            status_code=503, content={"code": "RAG_DISABLED", "message": "RAG 未启用"}
        )
    try:
        data = await rag.stats()
        return JSONResponse(status_code=200, content={"status": "ok", "data": data})
    except Exception as exc:  # noqa: BLE001
        return JSONResponse(
            status_code=503,
            content={"code": "RAG_STATS_FAILED", "message": str(exc)[:200]},
        )


@router.delete("/sessions/{user_id}/{session_id}/checkpoint")
async def delete_session_checkpoint(
    user_id: int, session_id: str, request: Request
) -> JSONResponse:
    """M6-11：Java BFF 删除会话时同步清理 Python LangGraph checkpointer。"""
    try:
        body = await request.body()
        headers = {key.lower(): value for key, value in request.headers.items()}
        request.app.state.hmac_verifier.verify(request.method, request.url.path, body, headers)
        chat_service = request.app.state.chat_service
        cleared = await chat_service.delete_checkpoint(user_id, session_id)
        return JSONResponse(
            status_code=200,
            content={
                "status": "ok",
                "data": {"userId": user_id, "sessionId": session_id, "cleared": cleared},
            },
        )
    except HmacError as exc:
        return JSONResponse(
            status_code=exc.http_status, content={"code": exc.code, "message": exc.message}
        )
