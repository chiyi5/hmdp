"""工具白名单、参数 Schema 与执行（M4-09/M4-12 + M6-04/05/06）。

安全边界：
- 模型只能看到非确认类工具（读工具 + 画像偏好写入）；
- 写工具（claim_voucher / seckill_voucher）标记 requires_confirm=True，
  普通 execute() 一律拒绝，只能由 confirm_write interrupt 人工确认后走 execute_write()；
- 参数先过 Pydantic 强校验，结果统一裁剪到 4KB。
"""

from __future__ import annotations

import asyncio
import json
import uuid
from dataclasses import dataclass
from typing import Any

from pydantic import BaseModel, ConfigDict, Field, ValidationError

from ..clients.java_client import JavaToolClient, ToolContext
from ..domain import ToolResult


class SearchShopsArgs(BaseModel):
    model_config = ConfigDict(extra="forbid")

    keyword: str | None = Field(default=None, max_length=50)
    type_id: int | None = Field(default=None, gt=0)
    x: float | None = Field(default=None, ge=-180, le=180)
    y: float | None = Field(default=None, ge=-90, le=90)
    max_avg_price: int | None = Field(default=None, ge=0)
    sort_by: str | None = Field(default=None, pattern="^(score|price)$")
    page: int = Field(default=1, ge=1, le=1000)


class GetShopDetailArgs(BaseModel):
    model_config = ConfigDict(extra="forbid")

    shop_id: int = Field(gt=0)


class ListVouchersArgs(BaseModel):
    model_config = ConfigDict(extra="forbid")

    shop_id: int | None = Field(default=None, gt=0)
    voucher_id: int | None = Field(default=None, gt=0)
    limit: int = Field(default=5, ge=1, le=20)


class GetOrderResultArgs(BaseModel):
    model_config = ConfigDict(extra="forbid")

    request_id: str = Field(min_length=4, max_length=64)


class GetProfileArgs(BaseModel):
    model_config = ConfigDict(extra="forbid")

    limit: int = Field(default=8, ge=1, le=20)


class UpdatePreferenceArgs(BaseModel):
    model_config = ConfigDict(extra="forbid")

    tags: list[str] = Field(min_length=1, max_length=8)
    evidence: str | None = Field(default=None, max_length=200)


class ClaimVoucherArgs(BaseModel):
    model_config = ConfigDict(extra="forbid")

    voucher_id: int = Field(gt=0)
    idempotency_key: str = Field(min_length=4, max_length=128)


class SeckillVoucherArgs(BaseModel):
    model_config = ConfigDict(extra="forbid")

    voucher_id: int = Field(gt=0)
    idempotency_key: str = Field(min_length=4, max_length=128)


@dataclass(frozen=True)
class ToolSpec:
    name: str
    description: str
    args_model: type[BaseModel]
    timeout_seconds: float = 1.5
    requires_confirm: bool = False

    def schema_for_prompt(self) -> dict[str, Any]:
        return {
            "name": self.name,
            "description": self.description,
            "parameters": self.args_model.model_json_schema(),
        }


TOOL_SPECS: dict[str, ToolSpec] = {
    "search_shops": ToolSpec(
        name="search_shops",
        description=(
            "按关键词、类型、人均预算筛选店铺，只返回店铺摘要（最多 5 条 + total）。"
            "需要营业时间、地址详情或券列表时不要用本工具，改用 get_shop_detail 或 list_vouchers。"
        ),
        args_model=SearchShopsArgs,
    ),
    "get_shop_detail": ToolSpec(
        name="get_shop_detail",
        description=(
            "按 shopId 查询店铺详情与最多 5 张券；用户只给店名而不知道 shopId 时，"
            "先用 search_shops 找到店铺。"
        ),
        args_model=GetShopDetailArgs,
    ),
    "list_vouchers": ToolSpec(
        name="list_vouchers",
        description="按 shopId 或 voucherId 查询可用券与库存；只查券、不领券。",
        args_model=ListVouchersArgs,
    ),
    "get_order_result": ToolSpec(
        name="get_order_result",
        description="按 requestId 查询秒杀排队与落单结果。",
        args_model=GetOrderResultArgs,
    ),
    "get_profile": ToolSpec(
        name="get_profile",
        description="读取当前用户偏好 Top N 标签（最多 8 个），不含 PII。",
        args_model=GetProfileArgs,
        timeout_seconds=1.0,
    ),
    "update_preference": ToolSpec(
        name="update_preference",
        description="记录用户在对话中明确表达的口味、忌口或预算偏好（如“不吃辣”“人均80以内”）。",
        args_model=UpdatePreferenceArgs,
        timeout_seconds=1.5,
    ),
    "claim_voucher": ToolSpec(
        name="claim_voucher",
        description="领取普通优惠券；必须经过用户人工确认并提供 actionId 作为幂等键。",
        args_model=ClaimVoucherArgs,
        timeout_seconds=3.0,
        requires_confirm=True,
    ),
    "seckill_voucher": ToolSpec(
        name="seckill_voucher",
        description="参与秒杀券抢购，返回 requestId；必须经过用户人工确认并提供 actionId 作为幂等键。",
        args_model=SeckillVoucherArgs,
        timeout_seconds=3.0,
        requires_confirm=True,
    ),
}


class ToolRegistry:
    def __init__(self, client: JavaToolClient, default_timeout: float = 1.5) -> None:
        self._client = client
        self._default_timeout = default_timeout

    @property
    def names(self) -> list[str]:
        return list(TOOL_SPECS.keys())

    def schemas(self, *, include_writes: bool = False) -> list[dict[str, Any]]:
        return [
            spec.schema_for_prompt()
            for spec in TOOL_SPECS.values()
            if include_writes or not spec.requires_confirm
        ]

    def validate(self, name: str, arguments: dict[str, Any]) -> tuple[BaseModel | None, str | None]:
        spec = TOOL_SPECS.get(name)
        if spec is None:
            return None, f"未知工具：{name}"
        try:
            return spec.args_model.model_validate(arguments), None
        except ValidationError as exc:
            return None, f"{name} 参数不合法：{exc.errors()[0].get('msg', 'invalid')}"

    async def load_profile(self, ctx: ToolContext, limit: int = 8) -> ToolResult:
        """上下文阶段加载用户 Top N 画像，失败不阻断对话。"""
        try:
            async with asyncio.timeout(min(self._default_timeout, 1.0)):
                return trim_payload(await self._client.get_profile(ctx, limit=limit))
        except TimeoutError:
            return ToolResult(
                tool="get_profile",
                ok=False,
                code="TOOL_TIMEOUT",
                message="画像读取超时",
                retryable=True,
            )

    async def execute(self, name: str, arguments: dict[str, Any], ctx: ToolContext) -> ToolResult:
        model, error = self.validate(name, arguments)
        if model is None:
            return ToolResult(
                tool=name,
                ok=False,
                code="INVALID_ARGUMENT",
                message=error or "参数不合法",
                retryable=False,
                arguments=arguments,
            )
        spec = TOOL_SPECS[name]
        if spec.requires_confirm:
            return ToolResult(
                tool=name,
                ok=False,
                code="NEED_CONFIRM",
                message="写操作必须经过人工确认，禁止直接调用",
                retryable=False,
                arguments=arguments,
            )
        timeout = spec.timeout_seconds or self._default_timeout
        try:
            async with asyncio.timeout(timeout):
                if name == "search_shops":
                    result = await self._client.search_shops(ctx, model.model_dump())
                elif name == "get_shop_detail":
                    result = await self._client.get_shop_detail(ctx, model.model_dump())
                elif name == "list_vouchers":
                    result = await self._client.list_vouchers(ctx, model.model_dump())
                elif name == "get_order_result":
                    result = await self._client.get_order_result(ctx, model.request_id)  # type: ignore[attr-defined]
                elif name == "get_profile":
                    result = await self._client.get_profile(ctx, limit=model.limit)  # type: ignore[attr-defined]
                elif name == "update_preference":
                    idem = f"pref-{uuid.uuid4().hex[:12]}"
                    result = await self._client.update_preference(
                        ctx,
                        model.tags,  # type: ignore[attr-defined]
                        model.evidence,  # type: ignore[attr-defined]
                        idem,
                    )
                else:  # pragma: no cover - 白名单已排除
                    raise ValueError(f"未实现的工具：{name}")
        except TimeoutError:
            return ToolResult(
                tool=name,
                ok=False,
                code="TOOL_TIMEOUT",
                message=f"{name} 超过 {timeout}s",
                retryable=True,
                arguments=arguments,
            )
        return trim_payload(result)

    async def execute_write(
        self, name: str, arguments: dict[str, Any], ctx: ToolContext
    ) -> ToolResult:
        """仅供人工确认通过后的 execute_write 节点调用。"""
        model, error = self.validate(name, arguments)
        if model is None:
            return ToolResult(
                tool=name,
                ok=False,
                code="INVALID_ARGUMENT",
                message=error or "写工具参数不合法",
                retryable=False,
                arguments=arguments,
            )
        spec = TOOL_SPECS[name]
        if not spec.requires_confirm:
            return await self.execute(name, arguments, ctx)
        timeout = spec.timeout_seconds or 3.0
        try:
            async with asyncio.timeout(timeout):
                if name == "claim_voucher":
                    result = await self._client.claim_voucher(
                        ctx,
                        model.voucher_id,  # type: ignore[attr-defined]
                        model.idempotency_key,  # type: ignore[attr-defined]
                    )
                elif name == "seckill_voucher":
                    result = await self._client.seckill_voucher(
                        ctx,
                        model.voucher_id,  # type: ignore[attr-defined]
                        model.idempotency_key,  # type: ignore[attr-defined]
                    )
                else:  # pragma: no cover
                    raise ValueError(f"未实现的写工具：{name}")
        except TimeoutError:
            return ToolResult(
                tool=name,
                ok=False,
                code="TOOL_TIMEOUT",
                message=f"{name} 超过 {timeout}s，结果未知，请勿盲目重复提交",
                retryable=False,
                arguments=arguments,
            )
        return trim_payload(result)


def trim_payload(result: ToolResult, max_bytes: int = 4096) -> ToolResult:
    """把工具结果裁剪到 4KB；优先保留前几条，明确标记 truncated。"""
    if result.data is None:
        return result
    serialized = json.dumps(result.data, ensure_ascii=False)
    if len(serialized.encode("utf-8")) <= max_bytes:
        return result

    data = result.data
    if isinstance(data, dict) and isinstance(data.get("items"), list):
        items = data["items"]
        while (
            items
            and len(json.dumps({**data, "items": items}, ensure_ascii=False).encode("utf-8")) > max_bytes
        ):
            items = items[:-1]
        data = {**data, "items": items, "truncated": True}
    else:
        text = serialized
        while len(text.encode("utf-8")) > max_bytes and len(text) > 0:
            text = text[: int(len(text) * 0.8)]
        data = text + "…"
    return result.model_copy(update={"data": data})
