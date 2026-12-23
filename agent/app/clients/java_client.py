"""Java 内部工具 API 客户端（M4-04）。

只读请求失败重试 1 次；写请求不重试（M4 暂不接写工具）。
每个工具独立熔断：连续 3 次 5xx/超时后打开 5 秒，期间快速失败。
"""

from __future__ import annotations

import json
import time
from dataclasses import dataclass
from typing import Any

import httpx

from ..domain import ToolResult


@dataclass(frozen=True)
class ToolContext:
    user_id: int
    session_id: str
    trace_id: str
    delegation_token: str
    confirmed_at: str | None = None


class JavaToolClient:
    def __init__(
        self,
        base_url: str,
        connect_timeout_ms: int = 300,
        read_timeout_ms: int = 1500,
        max_retries: int = 1,
        max_connections: int = 100,
        max_keepalive_connections: int = 40,
        transport: httpx.AsyncBaseTransport | None = None,
    ) -> None:
        self._base_url = base_url.rstrip("/")
        self._max_retries = max_retries
        self._timeout = httpx.Timeout(
            connect=connect_timeout_ms / 1000,
            read=read_timeout_ms / 1000,
            write=read_timeout_ms / 1000,
            pool=read_timeout_ms / 1000,
        )
        limits = httpx.Limits(
            max_connections=max(10, max_connections),
            max_keepalive_connections=max(5, max_keepalive_connections),
        )
        self._client = httpx.AsyncClient(
            base_url=self._base_url,
            timeout=self._timeout,
            limits=limits,
            transport=transport,
            trust_env=False,
        )
        self._failures: dict[str, int] = {}
        self._open_until: dict[str, float] = {}
        self._failure_threshold = 3
        self._open_seconds = 5.0

    async def aclose(self) -> None:
        await self._client.aclose()

    async def search_shops(self, ctx: ToolContext, arguments: dict[str, Any]) -> ToolResult:
        params = {
            "keyword": arguments.get("keyword"),
            "typeId": arguments.get("type_id"),
            "maxAvgPrice": arguments.get("max_avg_price"),
            "sortBy": arguments.get("sort_by"),
            "page": arguments.get("page", 1),
            "x": arguments.get("x"),
            "y": arguments.get("y"),
        }
        return await self._get("search_shops", "/internal/agent/shops/search", ctx, params, arguments)

    async def get_shop_detail(self, ctx: ToolContext, arguments: dict[str, Any]) -> ToolResult:
        shop_id = arguments.get("shop_id")
        return await self._get("get_shop_detail", f"/internal/agent/shops/{shop_id}", ctx, None, arguments)

    async def list_vouchers(self, ctx: ToolContext, arguments: dict[str, Any]) -> ToolResult:
        params = {
            "shopId": arguments.get("shop_id"),
            "voucherId": arguments.get("voucher_id"),
            "limit": arguments.get("limit", 5),
        }
        return await self._get("list_vouchers", "/internal/agent/vouchers", ctx, params, arguments)

    async def get_profile(self, ctx: ToolContext, limit: int = 8) -> ToolResult:
        return await self._get(
            "get_profile", "/internal/agent/profile", ctx, {"limit": limit}, {"limit": limit}
        )

    async def get_order_result(self, ctx: ToolContext, request_id: str) -> ToolResult:
        return await self._get(
            "get_order_result",
            f"/internal/agent/orders/result/{request_id}",
            ctx,
            None,
            {"request_id": request_id},
        )

    async def claim_voucher(
        self, ctx: ToolContext, voucher_id: int, idempotency_key: str
    ) -> ToolResult:
        return await self._write(
            "POST",
            "claim_voucher",
            f"/internal/agent/vouchers/{voucher_id}/claim",
            ctx,
            idempotency_key=idempotency_key,
            body={},
            arguments={"voucher_id": voucher_id, "idempotency_key": idempotency_key},
        )

    async def seckill_voucher(
        self, ctx: ToolContext, voucher_id: int, idempotency_key: str
    ) -> ToolResult:
        return await self._write(
            "POST",
            "seckill_voucher",
            f"/internal/agent/seckill/{voucher_id}",
            ctx,
            idempotency_key=idempotency_key,
            body={},
            arguments={"voucher_id": voucher_id, "idempotency_key": idempotency_key},
        )

    async def update_preference(
        self,
        ctx: ToolContext,
        tags: list[str],
        evidence: str | None,
        idempotency_key: str,
    ) -> ToolResult:
        return await self._write(
            "PUT",
            "update_preference",
            "/internal/agent/profile",
            ctx,
            idempotency_key=idempotency_key,
            body={"tags": tags, "evidence": evidence or "用户对话中明确表达"},
            arguments={"tags": tags, "evidence": evidence},
        )

    # ---- RAG 服务级接口（M5-02 / M5-07）----
    # 使用 Java 在同步事件里签发的服务令牌（sub=0，scope=tools:read + rag:sync），
    # 不代表任何终端用户，因此不带 X-User-Id。

    async def list_rag_docs(
        self,
        token: str,
        doc_type: str,
        *,
        updated_after: str | None = None,
        page: int = 1,
        size: int = 100,
        trace_id: str = "",
    ) -> ToolResult:
        params = {
            "docType": doc_type,
            "updatedAfter": updated_after,
            "page": page,
            "size": size,
        }
        return await self._service_get(
            "list_rag_docs",
            "/internal/agent/rag/docs",
            token,
            params,
            {"docType": doc_type, "page": page, "size": size},
            trace_id,
        )

    async def get_rag_doc(
        self,
        token: str,
        doc_type: str,
        source_id: int,
        *,
        trace_id: str = "",
    ) -> ToolResult:
        return await self._service_get(
            "get_rag_doc",
            f"/internal/agent/rag/docs/{doc_type}/{source_id}",
            token,
            None,
            {"docType": doc_type, "sourceId": source_id},
            trace_id,
        )

    async def report_rag_status(
        self,
        token: str,
        items: list[dict[str, Any]],
        *,
        trace_id: str = "",
    ) -> ToolResult:
        headers = {
            "Authorization": f"Bearer {token}",
            "X-Trace-Id": trace_id,
            "Content-Type": "application/json",
        }
        started = time.perf_counter()
        try:
            response = await self._client.post(
                "/internal/agent/rag/docs/status",
                json={"items": items},
                headers=headers,
            )
        except httpx.HTTPError as exc:
            return ToolResult(
                tool="report_rag_status",
                ok=False,
                code="TOOL_UNAVAILABLE",
                message=f"状态回写失败：{exc.__class__.__name__}",
                retryable=True,
                arguments={"count": len(items)},
            )
        latency = int((time.perf_counter() - started) * 1000)
        return self._to_result("report_rag_status", response, {"count": len(items)}, latency)

    async def recent_conversation(self, ctx: ToolContext, limit: int = 6) -> ToolResult:
        """会话历史由 Java 维护；M5 只用于上下文拼装的预留接口。"""
        return ToolResult(tool="recent_conversation", ok=True, data={"items": []})

    async def _service_get(
        self,
        tool: str,
        path: str,
        token: str,
        params: dict[str, Any] | None,
        arguments: dict[str, Any],
        trace_id: str,
    ) -> ToolResult:
        clean_params = {key: value for key, value in (params or {}).items() if value is not None}
        headers = {"Authorization": f"Bearer {token}", "X-Trace-Id": trace_id}
        started = time.perf_counter()
        try:
            response = await self._client.get(path, params=clean_params, headers=headers)
        except httpx.HTTPError as exc:
            return ToolResult(
                tool=tool,
                ok=False,
                code="TOOL_UNAVAILABLE",
                message=f"RAG 取数失败：{exc.__class__.__name__}",
                retryable=True,
                arguments=arguments,
            )
        latency = int((time.perf_counter() - started) * 1000)
        return self._to_result(tool, response, arguments, latency)

    async def _get(
        self,
        tool: str,
        path: str,
        ctx: ToolContext,
        params: dict[str, Any] | None,
        arguments: dict[str, Any],
    ) -> ToolResult:
        if self._is_open(tool):
            return ToolResult(
                tool=tool,
                ok=False,
                code="TOOL_CIRCUIT_OPEN",
                message="工具暂时不可用（熔断中）",
                retryable=True,
                arguments=arguments,
            )

        clean_params = {key: value for key, value in (params or {}).items() if value is not None}
        headers = {
            "Authorization": f"Bearer {ctx.delegation_token}",
            "X-Trace-Id": ctx.trace_id,
            "X-Session-Id": ctx.session_id,
            "X-User-Id": str(ctx.user_id),
        }
        started = time.perf_counter()
        last_error: ToolResult | None = None
        attempts = 1 + max(0, self._max_retries)
        for attempt in range(attempts):
            try:
                response = await self._client.get(path, params=clean_params, headers=headers)
                latency = int((time.perf_counter() - started) * 1000)
                result = self._to_result(tool, response, arguments, latency)
                if result.ok or not result.retryable or attempt == attempts - 1:
                    self._record(tool, result)
                    return result
                last_error = result
            except httpx.TimeoutException:
                last_error = ToolResult(
                    tool=tool,
                    ok=False,
                    code="TOOL_TIMEOUT",
                    message="工具调用超时",
                    latency_ms=int((time.perf_counter() - started) * 1000),
                    retryable=True,
                    arguments=arguments,
                )
            except httpx.HTTPError as exc:
                last_error = ToolResult(
                    tool=tool,
                    ok=False,
                    code="TOOL_UNAVAILABLE",
                    message=f"工具调用失败：{exc.__class__.__name__}",
                    latency_ms=int((time.perf_counter() - started) * 1000),
                    retryable=True,
                    arguments=arguments,
                )
            await _sleep_before_retry(attempt)
        assert last_error is not None
        self._record(tool, last_error)
        return last_error

    async def _write(
        self,
        method: str,
        tool: str,
        path: str,
        ctx: ToolContext,
        *,
        idempotency_key: str,
        body: dict[str, Any],
        arguments: dict[str, Any],
    ) -> ToolResult:
        """写接口严格不自动重试，超时/故障返回明确状态，由幂等键查状态或人工重试。"""
        if self._is_open(tool):
            return ToolResult(
                tool=tool,
                ok=False,
                code="TOOL_CIRCUIT_OPEN",
                message="写工具暂时不可用（熔断中）",
                retryable=False,
                arguments=arguments,
            )
        headers = {
            "Authorization": f"Bearer {ctx.delegation_token}",
            "X-Trace-Id": ctx.trace_id,
            "X-Session-Id": ctx.session_id,
            "X-User-Id": str(ctx.user_id),
            "Idempotency-Key": idempotency_key,
            "Content-Type": "application/json",
        }
        if ctx.confirmed_at:
            headers["X-Action-Confirmed-At"] = ctx.confirmed_at
        started = time.perf_counter()
        try:
            response = await self._client.request(
                method,
                path,
                json=body,
                headers=headers,
                timeout=httpx.Timeout(connect=0.5, read=3.0, write=3.0, pool=3.0),
            )
            latency = int((time.perf_counter() - started) * 1000)
            result = self._to_result(tool, response, arguments, latency)
            # 写工具不自动重试
            result = result.model_copy(update={"retryable": False})
            self._record(tool, result)
            return result
        except httpx.TimeoutException:
            result = ToolResult(
                tool=tool,
                ok=False,
                code="TOOL_TIMEOUT",
                message="写操作响应超时，结果未知，请勿盲目重复提交",
                latency_ms=int((time.perf_counter() - started) * 1000),
                retryable=False,
                arguments=arguments,
            )
            self._record(tool, result)
            return result
        except httpx.HTTPError as exc:
            result = ToolResult(
                tool=tool,
                ok=False,
                code="TOOL_UNAVAILABLE",
                message=f"写操作调用失败：{exc.__class__.__name__}",
                latency_ms=int((time.perf_counter() - started) * 1000),
                retryable=False,
                arguments=arguments,
            )
            self._record(tool, result)
            return result

    def _to_result(
        self, tool: str, response: httpx.Response, arguments: dict[str, Any], latency: int
    ) -> ToolResult:
        status = response.status_code
        try:
            body = response.json()
        except json.JSONDecodeError:
            body = {}
        code = body.get("code") or f"HTTP_{status}"
        message = body.get("message") or response.text[:200]
        if status in (200, 202) and code == "OK":
            return ToolResult(
                tool=tool,
                ok=True,
                code="OK",
                message=message,
                data=body.get("data"),
                latency_ms=latency,
                arguments=arguments,
            )
        if status in (401, 403):
            return ToolResult(
                tool=tool,
                ok=False,
                code="TOOL_UNAUTHORIZED" if status == 403 else "UNAUTHORIZED",
                message=message or "委托令牌无效或 scope 不足",
                latency_ms=latency,
                retryable=False,
                arguments=arguments,
            )
        if status == 404:
            return ToolResult(
                tool=tool,
                ok=False,
                code=code or "NOT_FOUND",
                message=message or "资源不存在",
                latency_ms=latency,
                retryable=False,
                arguments=arguments,
            )
        if status == 429:
            return ToolResult(
                tool=tool,
                ok=False,
                code="RATE_LIMITED",
                message=message or "请求过于频繁",
                latency_ms=latency,
                retryable=True,
                arguments=arguments,
            )
        if status >= 500:
            return ToolResult(
                tool=tool,
                ok=False,
                code=code if code != "OK" else "TOOL_UNAVAILABLE",
                message=message or "工具服务异常",
                latency_ms=latency,
                retryable=True,
                arguments=arguments,
            )
        return ToolResult(
            tool=tool,
            ok=False,
            code=code,
            message=message or "工具返回业务性拒绝",
            latency_ms=latency,
            retryable=False,
            arguments=arguments,
        )

    def _is_open(self, tool: str) -> bool:
        open_until = self._open_until.get(tool, 0.0)
        if open_until <= time.time():
            return False
        return True

    def _record(self, tool: str, result: ToolResult) -> None:
        if result.ok:
            self._failures.pop(tool, None)
            self._open_until.pop(tool, None)
            return
        if not result.retryable:
            return
        failures = self._failures.get(tool, 0) + 1
        self._failures[tool] = failures
        if failures >= self._failure_threshold:
            self._open_until[tool] = time.time() + self._open_seconds
            self._failures[tool] = 0


async def _sleep_before_retry(attempt: int) -> None:
    if attempt <= 0:
        return
    import asyncio

    await asyncio.sleep(0.05 * attempt)
