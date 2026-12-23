from __future__ import annotations

import httpx

from app.clients.java_client import JavaToolClient, ToolContext


def ctx():
    return ToolContext(user_id=1, session_id="s-1", trace_id="trace-0001", delegation_token="delegation")


def make_client(handler, retries=1):
    return JavaToolClient("http://java.test", max_retries=retries, transport=httpx.MockTransport(handler))


async def test_success_maps_envelope_and_sends_context_headers():
    seen = {}

    def handler(request: httpx.Request):
        seen["auth"] = request.headers.get("authorization")
        seen["trace"] = request.headers.get("x-trace-id")
        seen["session"] = request.headers.get("x-session-id")
        return httpx.Response(200, json={"code": "OK", "data": {"items": [{"shopId": 1}]}})

    client = make_client(handler)
    result = await client.search_shops(ctx(), {"keyword": "火锅"})
    assert result.ok and result.code == "OK"
    assert seen["auth"] == "Bearer delegation"
    assert seen["trace"] == "trace-0001"
    assert seen["session"] == "s-1"


async def test_403_is_not_retried():
    calls = {"n": 0}

    def handler(request: httpx.Request):
        calls["n"] += 1
        return httpx.Response(403, json={"code": "TOOL_UNAUTHORIZED", "message": "scope"})

    result = await make_client(handler).search_shops(ctx(), {})
    assert result.ok is False
    assert result.code == "TOOL_UNAUTHORIZED"
    assert result.retryable is False
    assert calls["n"] == 1


async def test_500_is_retried_once_then_fails():
    calls = {"n": 0}

    def handler(request: httpx.Request):
        calls["n"] += 1
        return httpx.Response(503, json={"code": "AGENT_UNAVAILABLE"})

    result = await make_client(handler).search_shops(ctx(), {})
    assert result.ok is False
    assert result.retryable is True
    assert calls["n"] == 2


async def test_timeout_maps_to_tool_timeout():
    calls = {"n": 0}

    def handler(request: httpx.Request):
        calls["n"] += 1
        raise httpx.ReadTimeout("slow", request=request)

    result = await make_client(handler).search_shops(ctx(), {})
    assert result.code == "TOOL_TIMEOUT"
    assert calls["n"] == 2


async def test_circuit_opens_after_three_failures():
    calls = {"n": 0}

    def handler(request: httpx.Request):
        calls["n"] += 1
        return httpx.Response(500, json={"code": "INTERNAL_ERROR"})

    client = make_client(handler)
    for _ in range(3):
        await client.search_shops(ctx(), {})
    assert calls["n"] == 6  # 每次 2 次尝试

    result = await client.search_shops(ctx(), {})
    assert result.code == "TOOL_CIRCUIT_OPEN"
    assert calls["n"] == 6  # 熔断期间不再发请求
