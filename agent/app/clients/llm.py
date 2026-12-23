"""LLM 提供者：DeepSeek 真实模式与确定性 Mock 模式（M4-05/M4-06）。

- 真实模式使用 langchain-openai 的 ChatOpenAI，兼容 DeepSeek 的 OpenAI 协议；
- 结构化输出采用“提示词约束 + JSON 解析 + 一次重试”，避免不同供应商 JSON Schema 支持差异；
- Mock 模式不依赖网络与 Key，按关键词给出意图、计划和可读回答，用于离线回归与 CI。
"""

from __future__ import annotations

import json
import re
from collections.abc import AsyncIterator
from typing import Any, Protocol

from langchain_openai import ChatOpenAI

from ..config import Settings
from ..domain import Intent, IntentResult, PlanResult, Slots, TokenUsage, ToolCall
from ..graph.prompts import COMPOSE_SYSTEM, PLAN_SYSTEM, REWRITE_SYSTEM, ROUTE_SYSTEM

_JSON_OBJECT = re.compile(r"\{.*\}", re.DOTALL)
_FOOD_TERMS = [
    "火锅",
    "川菜",
    "烤肉",
    "日料",
    "日本料理",
    "咖啡",
    "甜品",
    "烧烤",
    "小龙虾",
    "自助",
    "早茶",
    "面馆",
    "粤菜",
    "湘菜",
    "西餐",
]
_OUT_OF_SCOPE_TERMS = ["天气", "股票", "基金", "写代码", "翻译", "政治", "世界杯", "彩票"]
_GREETING = re.compile(
    r"你好|您好|在吗|谢谢|多谢|感谢|辛苦了|哈喽|嗨|再见|拜拜|好的|没事了|不用了"
    r"|(?<![a-z])(?:hi|hello|thanks|bye)(?![a-z])",
    re.IGNORECASE,
)
_KNOWLEDGE_TERMS = ["评价", "招牌", "好吃吗", "怎么样", "探店", "推荐菜", "口碑"]
_CLAIM_TERMS = ["领券", "领取", "帮我领", "领一下", "领这张", "领张"]
_SECKILL_TERMS = ["秒杀", "抢购", "帮我抢", "抢一下", "抢这张"]
# 写意图 → 触发词；多轮改写时用来确认写意图来自用户原话
WRITE_ACTIONS = {"claim": _CLAIM_TERMS, "seckill": _SECKILL_TERMS}
_ORDER_RESULT_TERMS = ["订单", "排队", "结果", "状态", "查单"]
_ORDER_TERMS = ["秒杀", "订单", "排队", "抢购", "下单"]
_COUPON_TERMS = ["券", "优惠", "团购", "打折", "代金券"]
_DETAIL_TERMS = ["详情", "地址", "营业", "几点", "电话", "在哪", "怎么走", "人均多少"]
RECOMMEND_TERMS = ["推荐", "附近", "好吃", "吃什么", "哪家", "找家", "找一家", "随便", "找点吃", "找吃的"]
_PREFERENCE_CUES = ["不吃辣", "不要辣", "喜欢吃", "喜欢", "爱吃", "偏好", "记住", "口味", "忌口", "清淡"]

_FOOD = "|".join(_FOOD_TERMS)
_FOOD_LIST = rf"(?:{_FOOD})(?:(?:和|、|跟|或者?|以及)(?:{_FOOD}))*"
# 否定词和品类之间只允许“吃/去/推荐”这类虚词：“不要太贵的火锅”不是不要火锅
_NEGATION_GAP = r"(?:再|去|吃|推荐|给我|选|来|点|喝|那种|什么)*"
_DISLIKE = re.compile(rf"(?:不太?喜欢|不是很喜欢|不太?爱|讨厌|不吃|不能吃){_NEGATION_GAP}({_FOOD_LIST})")
_NOT_NOW = re.compile(
    rf"(?:不太?想|不要|别|除了){_NEGATION_GAP}({_FOOD_LIST})"
    rf"|({_FOOD_LIST})(?:都|已经)?(?:吃腻了?|除外|以外|就算了)"
)
_NOT_SPICY = re.compile(r"(?:不吃|不要|不能吃|不太?喜欢吃?|不太?爱吃|怕)(?:太)?辣")

# 规则能“解释”的词：意图词、品类、价格、编号和虚词。去掉它们后剩下的就是规则没看懂的部分
_SHOP_LABEL = re.compile(r"[^\s，。？！,?!]*（店铺\s*\d+）")
_EXPLAINED = re.compile(
    r"(?:人均|预算)?\s*\d+\s*(?:元|块)?\s*(?:以内|以下|左右)?"
    r"|(?:shopId|voucherId|requestId)|r-[A-Za-z0-9_-]+|01[0-9A-HJKMNP-TV-Z]{24}"
    r"|人均|预算|店铺|商家|编号|单号|请求",
    re.IGNORECASE,
)
RULE_CONFIDENT = 0.9
_INTENT_WORDS = re.compile(
    "|".join(
        re.escape(word)
        for word in sorted(
            {
                *_FOOD_TERMS, *_KNOWLEDGE_TERMS, *_CLAIM_TERMS, *_SECKILL_TERMS, *_ORDER_RESULT_TERMS,
                *_ORDER_TERMS, *_COUPON_TERMS, *_DETAIL_TERMS, *RECOMMEND_TERMS, *_PREFERENCE_CUES,
                "领", "满减", "关门", "开门", "招牌菜",
            },
            key=len,
            reverse=True,
        )
    )
)
_FILLER = re.compile(
    r"帮我|帮忙|麻烦|请问|请|给我|我们|我|你|想要|想|需要|要|有没有|还有|有|什么|哪些|哪里|哪|多少"
    r"|几家|一家|一些|这家|那家|家|餐厅|饭店|饭馆|店|地方|一下|看看|看|查查|查|找|来|去|吃的|吃|喝"
    r"|的|了|吗|嘛|呢|吧|啊|呀|么|是|在|能|可以|还|都|和|与|以及|再|那|这|里|点|些|个|张|到|时间|附近|现在"
    r"|[\s，。！？、；：,.!?;:~～（）()“”\"]"
)
_LOCAL_LIFE = re.compile(rf"{_FOOD}|店|餐|吃|喝|券|菜")


class LLMProvider(Protocol):
    async def rewrite(
        self, question: str, history: list[dict[str, str]], usage: TokenUsage
    ) -> str: ...

    async def route(self, message: str, profile: dict[str, Any], usage: TokenUsage) -> IntentResult: ...

    async def plan(
        self,
        message: str,
        intent: IntentResult,
        tools: list[dict[str, Any]],
        usage: TokenUsage,
        retry: bool = False,
    ) -> PlanResult: ...

    def compose_stream(
        self,
        question: str,
        profile: dict[str, Any],
        tool_results: list[dict[str, Any]],
        prefix: str = "",
        knowledge: str = "",
    ) -> AsyncIterator[str]: ...


def extract_shop_id(text: str) -> int | None:
    patterns = [r"shopId\s*[=:：]?\s*(\d+)", r"店铺\s*(\d+)", r"商家\s*(\d+)"]
    for pattern in patterns:
        match = re.search(pattern, text, re.IGNORECASE)
        if match:
            return int(match.group(1))
    return None


def extract_voucher_id(text: str) -> int | None:
    patterns = [
        r"voucherId\s*[=:：]?\s*(\d+)",
        r"(?:优惠券|秒杀券|代金券|券)\s*(?:id|ID|编号|#)?\s*[=:：]?\s*(\d+)",
        r"(\d+)\s*号(?:优惠券|秒杀券|代金券|券)",
        r"(?:领取|领券|秒杀|抢购)\s*(?:id|ID|#)?\s*(\d+)",
    ]
    for pattern in patterns:
        match = re.search(pattern, text, re.IGNORECASE)
        if match:
            return int(match.group(1))
    return None


def extract_request_id(text: str) -> str | None:
    patterns = [
        r"requestId\s*[=:：]?\s*([A-Za-z0-9_-]{6,64})",
        r"(?:请求|单号|订单)\s*(?:id|ID|号)?\s*[=:：]?\s*([0-9A-HJKMNP-TV-Z]{20,32}|r-[A-Za-z0-9_-]{4,32})",
        r"\b(r-[A-Za-z0-9_-]{4,32})\b",
        r"\b(01[0-9A-HJKMNP-TV-Z]{24})\b",
    ]
    for pattern in patterns:
        match = re.search(pattern, text)
        if match:
            return match.group(1)
    return None


def extract_preference_tags(text: str) -> list[str]:
    tags: list[str] = []
    if _NOT_SPICY.search(text):
        tags.append("不吃辣")
    # “不喜欢/不吃”是长期偏好，要记住；“今天不想吃”只影响这一次
    tags.extend(f"不吃{term}" for term in _negated_foods(_DISLIKE, text))
    excluded = extract_excluded(text)
    if "清淡" in text:
        tags.append("清淡")
    if any(cue in text for cue in ("记住", "喜欢", "偏好", "爱吃")):
        for term in _FOOD_TERMS:
            if term in text and term not in tags and term not in excluded:
                tags.append(term)
        price = extract_max_price(text)
        if price is not None:
            if price <= 50:
                tags.append("人均50以内")
            elif price <= 100:
                tags.append("人均100以内")
            elif price <= 200:
                tags.append("人均200以内")
    return tags[:5]


def extract_max_price(text: str) -> int | None:
    patterns = [r"人均\s*(\d+)", r"(\d+)\s*元\s*(?:以内|以下|左右)?", r"预算\s*(\d+)"]
    for pattern in patterns:
        match = re.search(pattern, text)
        if match:
            value = int(match.group(1))
            if 0 < value <= 100_000:
                return value
    return None


def extract_page(text: str) -> int:
    match = re.search(r"第\s*(\d{1,3})\s*页", text)
    return max(1, int(match.group(1))) if match else 1


def extract_excluded(text: str) -> list[str]:
    return list(dict.fromkeys(_negated_foods(_DISLIKE, text) + _negated_foods(_NOT_NOW, text)))


def _negated_foods(pattern: re.Pattern[str], text: str) -> list[str]:
    matched = " ".join(group for match in pattern.finditer(text) for group in match.groups() if group)
    return re.findall(_FOOD, matched)


def extract_keyword(text: str) -> str | None:
    excluded = extract_excluded(text)
    for term in _FOOD_TERMS:
        if term in text and term not in excluded:
            return term
    return None


def unexplained(text: str) -> str:
    """规则没看懂的部分。“附近人均100以内的火锅” → 空；“适合遛娃的店” → “适合遛娃”。"""
    rest = _SHOP_LABEL.sub("", text)
    rest = _GREETING.sub("", rest)
    for pattern in (_DISLIKE, _NOT_NOW, _NOT_SPICY, _EXPLAINED, _INTENT_WORDS):
        rest = pattern.sub(" ", rest)
    return _FILLER.sub("", rest)


def _confidence(intent: Intent, slots: Slots, text: str, rest: str) -> float:
    """规则能解释整句话才给高分；低分的句子交给 LLM。"""
    if intent in (Intent.CHITCHAT, Intent.OUT_OF_SCOPE):
        return RULE_CONFIDENT
    has_id = bool(slots.shop_id or slots.voucher_id or slots.request_id)
    if has_id:
        limit = 6
    elif intent == Intent.KNOWLEDGE:
        limit = 8  # 检索用的是整句原文，店名没被识别也不影响
    else:
        limit = 1
    # 既要“推荐”又问“评价/券/营业时间”，规则只会顾上一头
    mixed = intent in (Intent.KNOWLEDGE, Intent.COUPON, Intent.DETAIL) and _wants_recommendation(text)
    empty_search = intent == Intent.SEARCH and not (slots.keyword or slots.max_avg_price)
    if len(rest) > limit or (mixed and not has_id) or (empty_search and not has_id):
        return 0.4
    return RULE_CONFIDENT


def _wants_recommendation(text: str) -> bool:
    text = text.replace("推荐菜", "").replace("好吃吗", "")
    return any(term in text for term in RECOMMEND_TERMS)


def rule_route(message: str) -> IntentResult:
    # 去掉寒暄再判断，避免“你好，帮我推荐一家火锅”被当成闲聊
    text = _GREETING.sub("", message).strip(" ，。！？,.!?~～")
    only_greeting = text != message.strip() and not _FILLER.sub("", text)
    lowered = text.lower()
    voucher_id = extract_voucher_id(text)
    request_id = extract_request_id(text)
    pref_tags = extract_preference_tags(text)
    slots = Slots(
        keyword=extract_keyword(text),
        max_avg_price=extract_max_price(text),
        shop_id=extract_shop_id(text),
        voucher_id=voucher_id,
        request_id=request_id,
        preference_tags=pref_tags,
        exclude_keywords=extract_excluded(text),
        page=extract_page(text),
    )
    if only_greeting:
        intent = Intent.CHITCHAT
    elif any(term in lowered for term in _OUT_OF_SCOPE_TERMS) and not _LOCAL_LIFE.search(text):
        intent = Intent.OUT_OF_SCOPE
    elif request_id and any(term in text for term in _ORDER_RESULT_TERMS):
        intent = Intent.ORDER
        slots.action = "order_result"
    elif any(term in text for term in _SECKILL_TERMS) and (voucher_id or slots.shop_id):
        intent = Intent.ORDER
        slots.action = "seckill"
    elif any(term in text for term in _CLAIM_TERMS) and (voucher_id or slots.shop_id):
        intent = Intent.COUPON
        slots.action = "claim"
    elif any(term in text for term in _ORDER_TERMS):
        intent = Intent.ORDER
        if request_id:
            slots.action = "order_result"
    elif any(term in text for term in _KNOWLEDGE_TERMS):
        intent = Intent.KNOWLEDGE
    elif any(term in text for term in _COUPON_TERMS):
        intent = Intent.COUPON
    elif any(term in text for term in _DETAIL_TERMS):
        intent = Intent.DETAIL
    elif pref_tags and not any(term in text for term in RECOMMEND_TERMS) and not slots.shop_id:
        intent = Intent.RECOMMEND
        slots.action = "update_profile"
    elif slots.shop_id:
        # 已经指明是哪家店：问菜走知识库，其余看详情，不再重新搜店
        asks_food = any(term in text for term in ("好吃", "吃什么"))
        intent = Intent.KNOWLEDGE if asks_food else Intent.DETAIL
    elif any(term in text for term in RECOMMEND_TERMS) or slots.keyword:
        intent = Intent.RECOMMEND
    else:
        intent = Intent.SEARCH
    rest = unexplained(text)
    if intent in (Intent.DETAIL, Intent.COUPON) and not (slots.shop_id or slots.keyword):
        # “海底捞几点营业”：没看懂的部分很可能就是店名，留给模型不可用时兜底搜索
        if not slots.voucher_id and 2 <= len(rest) <= 12:
            slots.keyword = rest
    return IntentResult(
        intent=intent,
        slots=slots,
        confidence=_confidence(intent, slots, text, rest),
        reason="keyword-rule",
    )


def trust_llm_slots(llm: IntentResult, rule: IntentResult) -> IntentResult:
    """模型只负责理解意图、关键词和预算；编号、写操作和偏好一律以用户原话中的规则抽取为准。"""
    slots = rule.slots.model_copy()
    keyword = (llm.slots.keyword or "").strip()[:50]
    slots.keyword = keyword if keyword and keyword not in slots.exclude_keywords else None
    slots.max_avg_price = llm.slots.max_avg_price or slots.max_avg_price
    return llm.model_copy(update={"slots": slots})


def rule_plan(message: str, intent: IntentResult, retry: bool = False) -> PlanResult:
    slots = intent.slots
    if slots.action == "update_profile" and slots.preference_tags:
        return PlanResult(
            calls=[
                ToolCall(
                    name="update_preference",
                    arguments={"tags": slots.preference_tags, "evidence": message[:120]},
                )
            ],
            reason="rule-plan-profile",
        )
    if intent.intent == Intent.ORDER and slots.request_id:
        return PlanResult(
            calls=[ToolCall(name="get_order_result", arguments={"request_id": slots.request_id})],
            reason="rule-plan-order-result",
        )
    if intent.intent in (Intent.RECOMMEND, Intent.SEARCH):
        args: dict[str, Any] = {"page": slots.page}
        if slots.keyword:
            args["keyword"] = slots.keyword
        if slots.max_avg_price is not None and not retry:
            args["max_avg_price"] = slots.max_avg_price
        if slots.type_id:
            args["type_id"] = slots.type_id
        if slots.x is not None and slots.y is not None:
            args["x"] = slots.x
            args["y"] = slots.y
        calls = [ToolCall(name="search_shops", arguments=args)]
        if slots.preference_tags and not retry:
            calls.append(
                ToolCall(
                    name="update_preference",
                    arguments={"tags": slots.preference_tags, "evidence": message[:120]},
                )
            )
        return PlanResult(calls=calls, reason="rule-plan")
    if intent.intent == Intent.DETAIL:
        if slots.shop_id:
            return PlanResult(
                calls=[ToolCall(name="get_shop_detail", arguments={"shop_id": slots.shop_id})],
                reason="rule-plan",
            )
        args = {"keyword": slots.keyword} if slots.keyword else {}
        args["page"] = 1
        return PlanResult(calls=[ToolCall(name="search_shops", arguments=args)], reason="rule-plan")
    if intent.intent == Intent.COUPON:
        if slots.voucher_id:
            return PlanResult(
                calls=[ToolCall(name="list_vouchers", arguments={"voucher_id": slots.voucher_id})],
                reason="rule-plan",
            )
        if slots.shop_id:
            return PlanResult(
                calls=[ToolCall(name="list_vouchers", arguments={"shop_id": slots.shop_id})],
                reason="rule-plan",
            )
        args = {"keyword": slots.keyword} if slots.keyword else {}
        return PlanResult(calls=[ToolCall(name="search_shops", arguments=args)], reason="rule-plan")
    return PlanResult(calls=[], reason="rule-plan-none")


class MockProvider:
    """确定性实现：同一输入永远得到同一意图、计划与回答，便于回归复现。"""

    async def rewrite(
        self, question: str, history: list[dict[str, str]], usage: TokenUsage
    ) -> str:
        return question

    async def route(self, message: str, profile: dict[str, Any], usage: TokenUsage) -> IntentResult:
        usage.input += max(1, len(message) // 4)
        usage.output += 20
        return rule_route(message)

    async def plan(
        self,
        message: str,
        intent: IntentResult,
        tools: list[dict[str, Any]],
        usage: TokenUsage,
        retry: bool = False,
    ) -> PlanResult:
        usage.input += 60
        usage.output += 30
        return rule_plan(message, intent, retry=retry)

    async def compose_stream(
        self,
        question: str,
        profile: dict[str, Any],
        tool_results: list[dict[str, Any]],
        prefix: str = "",
        knowledge: str = "",
    ) -> AsyncIterator[str]:
        answer = _mock_answer(question, profile, tool_results, prefix, knowledge)
        for sentence in re.split(r"(?<=[。！？])", answer):
            if sentence:
                yield sentence


class DeepSeekProvider:
    def __init__(self, settings: Settings) -> None:
        self._llm = ChatOpenAI(
            model=settings.deepseek_model,
            api_key=settings.deepseek_api_key,
            base_url=settings.deepseek_base_url,
            timeout=settings.llm_timeout_seconds,
            max_retries=settings.llm_max_retries,
            temperature=0.2,
            extra_body={"thinking": {"type": "enabled" if settings.deepseek_thinking else "disabled"}},
        )

    async def route(self, message: str, profile: dict[str, Any], usage: TokenUsage) -> IntentResult:
        prompt = f"用户问题：{message}\n用户画像：{json.dumps(profile, ensure_ascii=False)}"
        raw, token_usage = await self._invoke_json(ROUTE_SYSTEM, prompt)
        usage.input += token_usage[0]
        usage.output += token_usage[1]
        return IntentResult.model_validate(raw)

    async def plan(
        self,
        message: str,
        intent: IntentResult,
        tools: list[dict[str, Any]],
        usage: TokenUsage,
        retry: bool = False,
    ) -> PlanResult:
        system = PLAN_SYSTEM.format(tools=json.dumps(tools, ensure_ascii=False))
        retry_hint = "\n上一次检索结果为空，本次放宽预算或关键词，不要重复完全相同的参数。" if retry else ""
        prompt = (
            f"用户问题：{message}\n"
            f"意图：{intent.model_dump_json()}\n"
            f"可用工具见 system；请给出计划。{retry_hint}"
        )
        raw, token_usage = await self._invoke_json(system, prompt)
        usage.input += token_usage[0]
        usage.output += token_usage[1]
        return PlanResult.model_validate(raw)

    async def compose_stream(
        self,
        question: str,
        profile: dict[str, Any],
        tool_results: list[dict[str, Any]],
        prefix: str = "",
        knowledge: str = "",
    ) -> AsyncIterator[str]:
        context = {
            "profile": profile,
            "tool_results": tool_results,
            "knowledge": knowledge,
        }
        messages = [
            ("system", COMPOSE_SYSTEM),
            (
                "human",
                f"用户问题：{question}\n"
                f"上下文：{json.dumps(context, ensure_ascii=False)}\n"
                f"已经发给用户的开场白：{prefix or '无'}\n"
                "如果开场白不为空，不要重复它，直接补充推荐理由或细节；"
                "使用 knowledge 时请保留 [n] 引用编号。"
                "否则请基于上下文回答。",
            ),
        ]
        async for chunk in self._llm.astream(messages):
            content = _chunk_text(chunk)
            if content:
                yield content

    async def rewrite(
        self, question: str, history: list[dict[str, str]], usage: TokenUsage
    ) -> str:
        lines = "\n".join(f"{item['role']}：{item['text']}" for item in history)
        raw, token_usage = await self._invoke_json(
            REWRITE_SYSTEM, f"最近对话：\n{lines}\n\n用户最新一句：{question}"
        )
        usage.input += token_usage[0]
        usage.output += token_usage[1]
        return str(raw.get("question") or "")

    async def _invoke_json(self, system: str, prompt: str) -> tuple[dict[str, Any], tuple[int, int]]:
        response = await self._llm.ainvoke([("system", system), ("human", prompt)])
        text = _chunk_text(response)
        raw = _parse_json(text)
        input_tokens, output_tokens = _usage_of(response)
        return raw, (input_tokens, output_tokens)


def create_llm_provider(settings: Settings) -> LLMProvider:
    if settings.llm_mode == "mock":
        return MockProvider()
    return DeepSeekProvider(settings)


def _parse_json(text: str) -> dict[str, Any]:
    cleaned = text.strip()
    if cleaned.startswith("```"):
        cleaned = re.sub(r"^```[a-zA-Z]*\s*", "", cleaned)
        cleaned = re.sub(r"\s*```$", "", cleaned)
    match = _JSON_OBJECT.search(cleaned)
    if not match:
        raise ValueError("模型未返回 JSON 对象")
    return json.loads(match.group(0))


def _chunk_text(chunk: Any) -> str:
    content = getattr(chunk, "content", chunk)
    if isinstance(content, str):
        return content
    if isinstance(content, list):
        parts = []
        for item in content:
            if isinstance(item, str):
                parts.append(item)
            elif isinstance(item, dict) and "text" in item:
                parts.append(str(item["text"]))
        return "".join(parts)
    return str(content) if content is not None else ""


def _usage_of(response: Any) -> tuple[int, int]:
    usage = getattr(response, "usage_metadata", None)
    if isinstance(usage, dict):
        return int(usage.get("input_tokens", 0)), int(usage.get("output_tokens", 0))
    metadata = getattr(response, "response_metadata", {}) or {}
    token_usage = metadata.get("token_usage") or metadata.get("usage") or {}
    if isinstance(token_usage, dict):
        return int(token_usage.get("prompt_tokens", 0)), int(token_usage.get("completion_tokens", 0))
    return 0, 0


def _mock_answer(
    question: str,
    profile: dict[str, Any],
    tool_results: list[dict[str, Any]],
    prefix: str = "",
    knowledge: str = "",
) -> str:
    if knowledge:
        excerpt = " ".join(knowledge.split())
        excerpt = excerpt.replace("检索到的资料（引用时使用方括号编号）：", "")[:120]
        lead = "根据检索到的资料：" if not prefix else ""
        return f"{lead}{excerpt} [1]。想看另一家或换个口味，可以告诉我店名。"
    for result in tool_results:
        tool = result.get("tool")
        ok = bool(result.get("ok"))
        code = str(result.get("code") or "")
        msg = str(result.get("message") or "")
        data = result.get("data")
        if tool == "claim_voucher":
            if ok:
                return "可在卡包中查看已领取的优惠券。" if prefix else "优惠券已领取成功，可在卡包中查看。"
            if code == "VOUCHER_ALREADY_CLAIMED":
                return "这张券你已经领过一次，每人限领一张；可以看看同店其他优惠券。"
            if code == "VOUCHER_IS_SECKILL":
                return "这是一张秒杀券，需要通过秒杀抢购参与，可以告诉我“帮我秒杀这张券”。"
            return f"领取未成功（{msg or code}），可以换一张优惠券试试。"
        if tool == "seckill_voucher":
            if ok and isinstance(data, dict):
                req_id = data.get("requestId") or ""
                if prefix:
                    return f"排队单号 {req_id}，卡片会自动刷新最终结果。"
                return f"秒杀请求已进入排队（单号 {req_id}），请稍候查看结果。"
            if code == "SECKILL_SOLD_OUT":
                return "很遗憾，该秒杀券已抢光，可以看看这家店的其他普通优惠券。"
            if code == "SECKILL_DUPLICATE":
                return "你已经参与过这张秒杀券的抢购，每人限购一单。"
            return f"秒杀未受理（{msg or code}），请稍后再试或选择其他活动。"
        if tool == "get_order_result":
            if ok and isinstance(data, dict):
                status_text = data.get("statusText") or data.get("status") or "未知"
                order_id = data.get("orderId")
                extra = f"，订单号 {order_id}" if order_id else ""
                return f"当前状态：{status_text}{extra}。"
            return f"未能查到该订单结果（{msg or code}），请核对请求单号。"
        if tool == "update_preference":
            if ok and isinstance(data, dict):
                raw_tags = data.get("tags") or []
                tags = [t.get("tag") for t in raw_tags if isinstance(t, dict) and t.get("tag")]
                joined = "、".join(tags[:5])
                return f"已记住你的偏好（当前偏好：{joined}），后续推荐会优先参考。"
            return "暂时没能保存你的偏好，请稍后再试。"
        if not ok or not isinstance(data, dict):
            continue
        if tool == "search_shops":
            items = data.get("items") or []
            if items:
                parts = []
                for item in items[:3]:
                    name = item.get("name") or "未命名店铺"
                    score = item.get("score")
                    price = item.get("avgPrice")
                    detail = [str(name)]
                    if score is not None:
                        detail.append(f"评分 {score}")
                    if price is not None:
                        detail.append(f"人均 {price} 元")
                    parts.append("，".join(detail))
                if prefix:
                    return "其中：" + "；".join(parts) + "。需要某家的营业时间或券，可以告诉我店名。"
                return (
                    f"找到 {len(items)} 家符合条件的店，比如："
                    + "；".join(parts)
                    + "。需要某家的营业时间或券，可以告诉我店名。"
                )
            return "可以放宽人均预算，或换个口味关键词试试。" if prefix else (
                "没查到符合条件的店。可以放宽人均预算，或换个口味关键词试试。"
            )
        if result.get("tool") == "get_shop_detail":
            address = data.get("address") or ""
            hours = data.get("openHours") or ""
            vouchers = data.get("vouchers") or []
            pieces = [f"评分 {data.get('score', '未知')}"] if prefix else [
                f"{data.get('name') or '这家店'} 的评分是 {data.get('score', '未知')}"
            ]
            if address:
                pieces.append(f"地址在{address}")
            if hours:
                pieces.append(f"营业时间 {hours}")
            if vouchers:
                pieces.append(f"有 {len(vouchers)} 张可用券")
            return "，".join(pieces) + "。"
        if result.get("tool") == "list_vouchers":
            items = data.get("items") or []
            if items:
                titles = "；".join(str(item.get("title") or "优惠券") for item in items[:3])
                if prefix:
                    return f"可用券：{titles}。需要我帮你确认领取流程吗？"
                return f"这家店有这些券：{titles}。需要我帮你确认领取流程吗？"
            return "这家店暂时没有可领取的券。"
    if prefix:
        return "可以补充位置或放宽预算，我再找一次。"
    if profile:
        return "我先按你的口味偏好找了一圈，但没查到明确结果；可以补充位置或人均预算吗？"
    return "没查到符合条件的店。可以告诉我大概位置、想吃什么和人均预算，我再找一次。"
