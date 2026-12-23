"""规则与 LLM 的分工：规则能解释整句话才走快路径，否则意图和规划都交给 LLM。"""

from __future__ import annotations

import pytest

from app.clients.llm import RULE_CONFIDENT, MockProvider, extract_excluded, rule_route
from app.config import Settings
from app.domain import Intent, IntentResult, PlanResult, Slots, ToolCall, ToolResult
from app.services.chat_service import ChatService

from .fakes import FakeJavaClient


@pytest.mark.parametrize(
    ("text", "intent"),
    [
        ("附近有什么好吃的，谢谢", Intent.RECOMMEND),
        ("你好，帮我推荐一家火锅", Intent.RECOMMEND),
        ("Hi, 附近的火锅", Intent.RECOMMEND),
        ("你好", Intent.CHITCHAT),
        ("好的谢谢", Intent.CHITCHAT),
        ("hello", Intent.CHITCHAT),
        ("今天天气怎么样", Intent.OUT_OF_SCOPE),
        ("推荐几只股票", Intent.OUT_OF_SCOPE),
    ],
)
def test_greeting_and_scope(text, intent):
    result = rule_route(text)
    assert result.intent == intent
    assert result.confidence >= RULE_CONFIDENT


@pytest.mark.parametrize(
    ("text", "excluded", "keyword", "tags"),
    [
        ("我不喜欢吃火锅，推荐点别的", ["火锅"], None, ["不吃火锅"]),
        ("不吃火锅和烤肉，推荐日料", ["火锅", "烤肉"], "日料", ["不吃火锅", "不吃烤肉"]),
        ("今天不想吃火锅", ["火锅"], None, []),  # 只是今天，不记成长期偏好
        ("除了火锅还有什么推荐", ["火锅"], None, []),
        ("火锅吃腻了，换个口味", ["火锅"], None, []),
        ("不要太贵的火锅", [], "火锅", []),  # 不要的是贵，不是火锅
        ("记住我喜欢火锅", [], "火锅", ["火锅"]),
        ("我不喜欢吃辣", [], None, ["不吃辣"]),
    ],
)
def test_negation(text, excluded, keyword, tags):
    slots = rule_route(text).slots
    assert extract_excluded(text) == excluded
    assert slots.keyword == keyword
    assert slots.preference_tags == tags


@pytest.mark.parametrize(
    "text",
    [
        "周末带爸妈吃饭，想要安静点能停车的地方",
        "这附近有没有适合遛娃的",
        "海底捞几点营业",
        "推荐几家评分高的烤肉店",
        "推荐一家日料，再帮我看看有没有券",
        "天气这么热，推荐家凉快的店",
    ],
)
def test_partially_understood_sentences_go_to_llm(text):
    assert rule_route(text).confidence < RULE_CONFIDENT


@pytest.mark.parametrize(
    "text",
    [
        "附近人均100以内的火锅",
        "随便找点吃的",
        "shopId 1 的评分和地址",
        "店铺 12 有什么优惠券",
        "帮我领券 5",
        "帮我秒杀券 10",
        "103茶餐厅有什么招牌菜和评价？",
        "新白鹿餐厅(运河上街店)（店铺 5）几点关门",
    ],
)
def test_fully_understood_sentences_stay_on_fast_path(text):
    assert rule_route(text).confidence >= RULE_CONFIDENT


class FakeLlm(MockProvider):
    def __init__(self, routed: IntentResult | Exception, plan: PlanResult | None = None) -> None:
        self.routed = routed
        self.planned = plan
        self.route_calls = 0
        self.plan_calls = 0

    async def route(self, message, profile, usage):
        self.route_calls += 1
        if isinstance(self.routed, Exception):
            raise self.routed
        return self.routed

    async def plan(self, message, intent, tools, usage, retry=False):
        self.plan_calls += 1
        if self.planned is None:
            return await super().plan(message, intent, tools, usage, retry=retry)
        return self.planned


def shop(shop_id: int, name: str) -> dict:
    return {"shopId": shop_id, "name": name, "score": 4.5, "avgPrice": 90}


def search_result(*shops: dict) -> ToolResult:
    return ToolResult(tool="search_shops", ok=True, data={"items": list(shops), "total": len(shops)})


async def run(llm: MockProvider, message: str, *results: ToolResult) -> tuple[FakeJavaClient, str]:
    client = FakeJavaClient()
    client.profile_result = ToolResult(tool="get_profile", ok=True, data={"tags": []})
    client.search_results = list(results)
    service = ChatService(Settings(llm_mode="mock", agent_internal_token="test-secret"), llm, client)
    events = [
        event
        async for event in service.stream(
            user_id=1,
            session_id="s-1",
            message=message,
            trace_id="trace-test-0001",
            delegation_token="delegation-token",
        )
    ]
    assert events[-1].event == "done"
    return client, "".join(event.data["text"] for event in events if event.event == "delta")


def calls_of(client: FakeJavaClient) -> list[tuple[str, dict]]:
    return [
        (name, {key: value for key, value in arguments.items() if value is not None})
        for name, arguments in client.calls
    ]


async def test_llm_handles_both_routing_and_planning():
    llm = FakeLlm(
        IntentResult(intent=Intent.RECOMMEND, slots=Slots(keyword="烤肉"), confidence=0.9),
        PlanResult(calls=[ToolCall(name="search_shops", arguments={"keyword": "烤肉", "sort_by": "score"})]),
    )
    client, _ = await run(llm, "推荐几家评分高的烤肉店", search_result(shop(1, "烤肉大院")))
    assert (llm.route_calls, llm.plan_calls) == (1, 1)
    assert calls_of(client) == [("search_shops", {"keyword": "烤肉", "sort_by": "score", "page": 1})]


async def test_shop_name_question_searches_then_reads_detail():
    llm = FakeLlm(IntentResult(intent=Intent.DETAIL, slots=Slots(keyword="海底捞"), confidence=0.9))
    client, _ = await run(llm, "海底捞几点营业", search_result(shop(12, "海底捞火锅(水晶城店)")))
    assert calls_of(client) == [
        ("search_shops", {"keyword": "海底捞", "page": 1}),
        ("get_shop_detail", {"shop_id": 12}),
    ]


async def test_shop_name_with_several_branches_lists_them():
    llm = FakeLlm(IntentResult(intent=Intent.DETAIL, slots=Slots(keyword="海底捞"), confidence=0.9))
    branches = search_result(shop(12, "海底捞(水晶城店)"), shop(13, "海底捞(大悦城店)"))
    client, answer = await run(llm, "海底捞几点营业", branches)
    assert [name for name, _ in client.calls] == ["search_shops"]
    assert "水晶城" in answer and "大悦城" in answer


async def test_llm_failure_falls_back_to_rules():
    client, answer = await run(
        FakeLlm(RuntimeError("llm down")), "海底捞几点营业", search_result(shop(12, "海底捞火锅"))
    )
    assert [name for name, _ in client.calls] == ["search_shops", "get_shop_detail"]
    assert answer


async def test_invented_ids_from_llm_are_dropped():
    llm = FakeLlm(
        IntentResult(
            intent=Intent.DETAIL,
            slots=Slots(keyword="海底捞", shop_id=999, voucher_id=888, action="claim", type_id=7),
            confidence=0.9,
        ),
        PlanResult(
            calls=[
                ToolCall(name="get_shop_detail", arguments={"shop_id": 999}),
                ToolCall(name="search_shops", arguments={"keyword": "海底捞", "type_id": 7}),
            ]
        ),
    )
    client, _ = await run(llm, "海底捞几点营业", search_result(shop(12, "海底捞火锅")))
    assert calls_of(client) == [
        ("search_shops", {"keyword": "海底捞", "page": 1}),
        ("get_shop_detail", {"shop_id": 12}),
    ]


async def test_disliked_food_is_filtered_and_remembered():
    results = search_result(shop(1, "辣府火锅"), shop(2, "蓝瓶咖啡"))
    client, answer = await run(MockProvider(), "我不喜欢吃火锅，推荐点别的", results)
    preference = next(arguments for name, arguments in client.calls if name == "update_preference")
    assert preference["tags"] == ["不吃火锅"]
    assert ("search_shops", {"page": 1}) in calls_of(client)
    assert "辣府火锅" not in answer


async def test_preference_is_kept_when_llm_plan_forgets_it():
    llm = FakeLlm(
        IntentResult(intent=Intent.RECOMMEND, confidence=0.9),
        PlanResult(calls=[ToolCall(name="search_shops", arguments={})]),
    )
    client, _ = await run(llm, "我不喜欢吃火锅，推荐适合遛娃的", search_result(shop(2, "亲子餐厅")))
    assert llm.plan_calls == 1
    preference = next(arguments for name, arguments in client.calls if name == "update_preference")
    assert preference["tags"] == ["不吃火锅"]


async def test_relaxed_budget_is_told_to_user():
    _, answer = await run(
        MockProvider(), "人均50以内的火锅", search_result(), search_result(shop(1, "辣府火锅"))
    )
    assert "没有找到人均 50 元以内的" in answer
    assert "按当前条件" not in answer


async def test_same_search_is_not_repeated_when_nothing_can_be_relaxed():
    client, answer = await run(MockProvider(), "附近有什么火锅", search_result(), search_result())
    assert len(client.calls) == 1
    assert "没查到" in answer
