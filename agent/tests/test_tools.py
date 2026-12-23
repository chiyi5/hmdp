from app.clients.java_client import ToolContext
from app.domain import ToolResult
from app.tools.registry import ToolRegistry, trim_payload


class DummyClient:
    async def search_shops(self, ctx, args):
        return ToolResult(tool="search_shops", ok=True, data={"items": [{"shopId": 1}], "total": 1})

    async def get_shop_detail(self, ctx, args):
        return ToolResult(tool="get_shop_detail", ok=True, data={"shopId": args["shop_id"]})

    async def list_vouchers(self, ctx, args):
        return ToolResult(tool="list_vouchers", ok=True, data={"items": []})

    async def get_profile(self, ctx, limit=8):
        return ToolResult(tool="get_profile", ok=True, data={"tags": []})


def ctx():
    return ToolContext(user_id=1, session_id="s", trace_id="t", delegation_token="d")


def test_registry_whitelist_and_argument_validation():
    registry = ToolRegistry(DummyClient())
    _, error = registry.validate("drop_table", {})
    assert error and "未知工具" in error

    _, error = registry.validate("get_shop_detail", {"shop_id": 0})
    assert error and "参数不合法" in error

    model, error = registry.validate("search_shops", {"max_avg_price": 100, "keyword": "火锅"})
    assert error is None
    assert model.max_avg_price == 100


async def test_execute_rejects_unknown_and_invalid():
    registry = ToolRegistry(DummyClient())
    unknown = await registry.execute("unknown", {}, ctx())
    assert unknown.ok is False and unknown.code == "INVALID_ARGUMENT"
    invalid = await registry.execute("search_shops", {"sort_by": "drop"}, ctx())
    assert invalid.ok is False and invalid.code == "INVALID_ARGUMENT"


def test_trim_payload_keeps_under_4kb_and_marks_truncated():
    huge = ToolResult(
        tool="search_shops",
        ok=True,
        data={"items": [{"name": "店" * 200, "id": i} for i in range(30)], "total": 30},
    )
    trimmed = trim_payload(huge)
    assert trimmed.data["truncated"] is True
    assert len(trimmed.data["items"]) < 30
