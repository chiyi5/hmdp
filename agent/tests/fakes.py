"""测试用假 Java 客户端：实现 ToolRegistry/ChatService 用到的方法。"""

from __future__ import annotations

from typing import Any

from app.clients.java_client import ToolContext
from app.domain import ToolResult


class FakeJavaClient:
    def __init__(self) -> None:
        self.calls: list[tuple[str, dict[str, Any]]] = []
        self.search_results: list[ToolResult] = []
        self.detail_result: ToolResult | None = None
        self.voucher_result: ToolResult | None = None
        self.profile_result: ToolResult | None = None
        self.claim_result: ToolResult | None = None
        self.seckill_result: ToolResult | None = None
        self.order_result: ToolResult | None = None
        self.update_profile_result: ToolResult | None = None
        self.delay_seconds = 0.0

    async def get_profile(self, ctx: ToolContext, limit: int = 8) -> ToolResult:
        if self.profile_result is not None:
            return self.profile_result
        return ToolResult(
            tool="get_profile",
            ok=True,
            data={"userId": ctx.user_id, "tags": [{"tag": "火锅", "weight": 2.0}]},
        )

    async def search_shops(self, ctx: ToolContext, arguments: dict[str, Any]) -> ToolResult:
        import asyncio

        self.calls.append(("search_shops", arguments))
        if self.delay_seconds:
            await asyncio.sleep(self.delay_seconds)
        if self.search_results:
            return self.search_results.pop(0)
        return ToolResult(
            tool="search_shops",
            ok=True,
            data={
                "items": [{"shopId": 12, "name": "蜀香园", "score": 4.8, "avgPrice": 88}],
                "total": 1,
                "truncated": False,
            },
        )

    async def get_shop_detail(self, ctx: ToolContext, arguments: dict[str, Any]) -> ToolResult:
        self.calls.append(("get_shop_detail", arguments))
        if self.detail_result is not None:
            return self.detail_result
        return ToolResult(
            tool="get_shop_detail",
            ok=True,
            data={
                "shopId": 12,
                "name": "蜀香园",
                "score": 4.8,
                "address": "某路 1 号",
                "openHours": "10:00-22:00",
                "vouchers": [],
            },
        )

    async def list_vouchers(self, ctx: ToolContext, arguments: dict[str, Any]) -> ToolResult:
        self.calls.append(("list_vouchers", arguments))
        if self.voucher_result is not None:
            return self.voucher_result
        return ToolResult(
            tool="list_vouchers",
            ok=True,
            data={
                "items": [
                    {
                        "voucherId": arguments.get("voucher_id") or 1,
                        "shopId": 1,
                        "title": "满 100 减 30",
                        "payValue": 7000,
                        "actualValue": 10000,
                        "type": 0,
                    }
                ],
                "total": 1,
                "truncated": False,
            },
        )

    async def claim_voucher(
        self, ctx: ToolContext, voucher_id: int, idempotency_key: str
    ) -> ToolResult:
        self.calls.append(
            (
                "claim_voucher",
                {
                    "voucher_id": voucher_id,
                    "idempotency_key": idempotency_key,
                    "confirmed_at": ctx.confirmed_at,
                    "trace_id": ctx.trace_id,
                },
            )
        )
        if self.claim_result is not None:
            return self.claim_result
        return ToolResult(
            tool="claim_voucher",
            ok=True,
            code="OK",
            message="领取成功",
            data={"voucherId": voucher_id, "status": "CLAIMED"},
        )

    async def seckill_voucher(
        self, ctx: ToolContext, voucher_id: int, idempotency_key: str
    ) -> ToolResult:
        self.calls.append(
            (
                "seckill_voucher",
                {
                    "voucher_id": voucher_id,
                    "idempotency_key": idempotency_key,
                    "confirmed_at": ctx.confirmed_at,
                    "trace_id": ctx.trace_id,
                },
            )
        )
        if self.seckill_result is not None:
            return self.seckill_result
        return ToolResult(
            tool="seckill_voucher",
            ok=True,
            code="OK",
            message="已进入排队",
            data={"requestId": "r-seckill-001", "status": "QUEUED", "statusText": "排队中"},
        )

    async def get_order_result(self, ctx: ToolContext, request_id: str) -> ToolResult:
        self.calls.append(("get_order_result", {"request_id": request_id}))
        if self.order_result is not None:
            return self.order_result
        return ToolResult(
            tool="get_order_result",
            ok=True,
            code="OK",
            data={"requestId": request_id, "status": "CREATED", "statusText": "下单成功", "orderId": 9001},
        )

    async def update_preference(
        self,
        ctx: ToolContext,
        tags: list[str],
        evidence: str | None,
        idempotency_key: str,
    ) -> ToolResult:
        self.calls.append(("update_preference", {"tags": tags, "evidence": evidence}))
        if self.update_profile_result is not None:
            return self.update_profile_result
        return ToolResult(
            tool="update_preference",
            ok=True,
            code="OK",
            data={"userId": ctx.user_id, "tags": [{"tag": t, "weight": 1.0} for t in tags]},
        )

    async def aclose(self) -> None:
        return None
