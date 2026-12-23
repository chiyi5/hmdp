"""M6 记忆、写操作工具、LangGraph interrupt/resume 确认恢复与卡片测试。"""

from __future__ import annotations

import httpx

from app.clients.java_client import JavaToolClient, ToolContext
from app.clients.llm import MockProvider
from app.config import Settings
from app.domain import ToolResult
from app.graph.nodes import _apply_profile_ranking, _sanitize_profile_tags
from app.services.chat_service import ChatService
from app.tools.registry import ToolRegistry

from .fakes import FakeJavaClient


def _settings(**overrides) -> Settings:
    values = {
        "llm_mode": "mock",
        "agent_internal_token": "test-secret",
        "graph_max_wall_seconds": 3.0,
    }
    values.update(overrides)
    return Settings(**values)


async def _collect(iterator) -> list:
    events = []
    async for item in iterator:
        events.append(item)
    return events


async def test_write_tools_blocked_from_direct_execution_and_prompt_schemas():
    client = FakeJavaClient()
    registry = ToolRegistry(client)
    ctx = ToolContext(user_id=1, session_id="s-1", trace_id="t-1", delegation_token="tok")

    read_names = {s["name"] for s in registry.schemas(include_writes=False)}
    assert "claim_voucher" not in read_names
    assert "seckill_voucher" not in read_names
    assert "get_order_result" in read_names
    assert "update_preference" in read_names

    direct = await registry.execute(
        "claim_voucher", {"voucher_id": 1, "idempotency_key": "act-direct"}, ctx
    )
    assert direct.ok is False
    assert direct.code == "NEED_CONFIRM"
    assert client.calls == []


async def test_java_client_write_accepts_202_and_never_retries():
    attempts = 0

    def handler(request: httpx.Request) -> httpx.Response:
        nonlocal attempts
        attempts += 1
        assert request.headers["Idempotency-Key"] == "act-seckill-1"
        assert request.headers["X-Action-Confirmed-At"] == "2026-12-16T10:00:00Z"
        if request.url.path.endswith("/seckill/10"):
            return httpx.Response(
                202,
                json={
                    "code": "OK",
                    "message": "已进入排队",
                    "data": {"requestId": "r-202", "status": "QUEUED"},
                },
            )
        return httpx.Response(500, json={"code": "INTERNAL_ERROR", "message": "boom"})

    client = JavaToolClient(
        "http://java.local",
        max_retries=2,
        transport=httpx.MockTransport(handler),
    )
    ctx = ToolContext(
        user_id=1,
        session_id="s-1",
        trace_id="t-1",
        delegation_token="tok",
        confirmed_at="2026-12-16T10:00:00Z",
    )
    ok_res = await client.seckill_voucher(ctx, 10, "act-seckill-1")
    assert ok_res.ok is True
    assert ok_res.data["requestId"] == "r-202"
    assert attempts == 1

    fail_res = await client.claim_voucher(ctx, 99, "act-seckill-1")
    assert fail_res.ok is False
    assert fail_res.retryable is False
    # 写接口即使 500 也绝不重试
    assert attempts == 2
    await client.aclose()


async def test_claim_voucher_interrupt_and_approved_resume():
    client = FakeJavaClient()
    service = ChatService(_settings(), MockProvider(), client)

    # 1) 发起领券：必须暂停并输出 need_confirm，绝不执行写操作
    events = await _collect(
        service.stream(
            user_id=1,
            session_id="s-claim",
            message="帮我领券 5",
            trace_id="tr-claim-1",
            delegation_token="read-token",
        )
    )
    event_names = [e.event for e in events]
    assert "need_confirm" in event_names
    assert events[-1].event == "done"
    assert events[-1].data["finishReason"] == "need_confirm"
    assert all(call[0] != "claim_voucher" for call in client.calls)

    confirm_payload = next(e.data for e in events if e.event == "need_confirm")
    action_id = confirm_payload["actionId"]
    assert confirm_payload["tool"] == "claim_voucher"
    assert confirm_payload["expiresIn"] == 120

    # 2) 用户确认：恢复图执行，携带 actionId 与 confirmedAt 调用写接口并输出卡片
    resumed = await _collect(
        service.resume(
            user_id=1,
            session_id="s-claim",
            action_id=action_id,
            approved=True,
            trace_id="tr-claim-2",
            delegation_token="write-token",
            confirmed_at="2026-12-16T10:01:00Z",
        )
    )
    assert any(e.event == "card" and e.data["cardType"] == "voucher_result" for e in resumed)
    assert resumed[-1].event == "done"
    write_calls = [c for c in client.calls if c[0] == "claim_voucher"]
    assert len(write_calls) == 1
    assert write_calls[0][1]["idempotency_key"] == action_id
    assert write_calls[0][1]["confirmed_at"] == "2026-12-16T10:01:00Z"
    assert write_calls[0][1]["trace_id"] == "tr-claim-2"

    # 3) 重复恢复同一 actionId：图已结束，应返回 ACTION_EXPIRED，不能再次写
    second = await _collect(
        service.resume(
            user_id=1,
            session_id="s-claim",
            action_id=action_id,
            approved=True,
            trace_id="tr-claim-3",
            delegation_token="write-token",
        )
    )
    assert second[-1].event == "error"
    assert second[-1].data["code"] == "ACTION_EXPIRED"
    assert len([c for c in client.calls if c[0] == "claim_voucher"]) == 1


async def test_claim_voucher_rejected_does_not_write():
    client = FakeJavaClient()
    service = ChatService(_settings(), MockProvider(), client)

    events = await _collect(
        service.stream(
            user_id=1,
            session_id="s-reject",
            message="帮我领券 5",
            trace_id="tr-rej-1",
            delegation_token="read-token",
        )
    )
    action_id = next(e.data["actionId"] for e in events if e.event == "need_confirm")

    resumed = await _collect(
        service.resume(
            user_id=1,
            session_id="s-reject",
            action_id=action_id,
            approved=False,
            trace_id="tr-rej-2",
            delegation_token="read-token",
        )
    )
    assert resumed[-1].event == "done"
    text = "".join(e.data["text"] for e in resumed if e.event == "delta")
    assert "已取消" in text
    assert all(c[0] != "claim_voucher" for c in client.calls)


async def test_seckill_voucher_interrupt_resume_and_order_result():
    client = FakeJavaClient()
    client.voucher_result = ToolResult(
        tool="list_vouchers",
        ok=True,
        data={
            "items": [
                {
                    "voucherId": 10,
                    "shopId": 1,
                    "title": "100元秒杀代金券",
                    "payValue": 8000,
                    "actualValue": 10000,
                    "type": 1,
                    "stock": 50,
                }
            ],
            "total": 1,
        },
    )
    service = ChatService(_settings(), MockProvider(), client)

    events = await _collect(
        service.stream(
            user_id=2,
            session_id="s-sk",
            message="帮我秒杀券 10",
            trace_id="tr-sk-1",
            delegation_token="read-token",
        )
    )
    confirm = next(e.data for e in events if e.event == "need_confirm")
    assert confirm["tool"] == "seckill_voucher"

    resumed = await _collect(
        service.resume(
            user_id=2,
            session_id="s-sk",
            action_id=confirm["actionId"],
            approved=True,
            trace_id="tr-sk-2",
            delegation_token="write-token",
        )
    )
    order_card = next(
        e.data for e in resumed if e.event == "card" and e.data["cardType"] == "order_status"
    )
    assert order_card["payload"]["requestId"] == "r-seckill-001"
    assert order_card["payload"]["status"] == "QUEUED"

    # 查询订单结果工具
    queried = await _collect(
        service.stream(
            user_id=2,
            session_id="s-sk-query",
            message="查一下订单 r-seckill-001 的结果",
            trace_id="tr-sk-3",
            delegation_token="read-token",
        )
    )
    assert any(c[0] == "get_order_result" for c in client.calls)
    assert any(e.event == "card" and e.data["cardType"] == "order_status" for e in queried)


async def test_delete_checkpoint_clears_interrupted_thread():
    client = FakeJavaClient()
    service = ChatService(_settings(), MockProvider(), client)
    events = await _collect(
        service.stream(
            user_id=3,
            session_id="s-clear",
            message="帮我领券 5",
            trace_id="tr-c-1",
            delegation_token="read-token",
        )
    )
    action_id = next(e.data["actionId"] for e in events if e.event == "need_confirm")
    cleared = await service.delete_checkpoint(3, "s-clear")
    assert cleared is True

    resumed = await _collect(
        service.resume(
            user_id=3,
            session_id="s-clear",
            action_id=action_id,
            approved=True,
            trace_id="tr-c-2",
            delegation_token="write-token",
        )
    )
    assert resumed[-1].event == "error"
    assert resumed[-1].data["code"] == "ACTION_EXPIRED"


def test_profile_ranking_boosts_matching_and_demotes_spicy_and_strips_pii():
    raw_tags = [
        {"tag": "咖啡", "weight": 0.9, "source": "EXPLICIT"},
        {"tag": "不吃辣", "weight": 1.0, "source": "EXPLICIT"},
        {"tag": "13812345678", "weight": 0.5, "source": "BEHAVIOR_WEAK"},
    ]
    sanitized = _sanitize_profile_tags(raw_tags)
    assert all("138" not in t["tag"] for t in sanitized)
    assert len(sanitized) == 2

    res = ToolResult(
        tool="search_shops",
        ok=True,
        data={
            "items": [
                {"id": 1, "name": "麻辣川菜火锅", "score": 49, "avgPrice": 90},
                {"id": 2, "name": "蓝瓶咖啡馆", "score": 45, "avgPrice": 45},
            ],
            "total": 2,
        },
    )
    ranked = _apply_profile_ranking(res, {"tags": sanitized})
    assert ranked.data["items"][0]["name"] == "蓝瓶咖啡馆"
    assert ranked.data["items"][1]["name"] == "麻辣川菜火锅"
