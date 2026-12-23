"""多轮对话：把依赖上文的追问改写成一句完整的话。

思路（先规则、后模型）：
1. 指代明确（“第一家”“它”“蜀香园”）→ 用上一轮的店铺/券列表替换，不调模型；
2. 只改条件（“那人均100以内的呢”“换成日料”“换一批”）→ 与上一轮搜索条件合并；
3. 规则处理不了、又明显依赖上文 → 交给 LLM 结合最近几轮对话改写；
4. 候选不止一个 → 反问用户，不猜。

改写后的句子会重新走意图识别、规划、检索和生成，下游节点不需要关心多轮。
本文件只有纯函数，不访问网络。
"""

from __future__ import annotations

import re
from dataclasses import dataclass
from typing import Any

from langchain_core.messages import AnyMessage

from ..clients.llm import (
    RECOMMEND_TERMS,
    WRITE_ACTIONS,
    extract_excluded,
    extract_keyword,
    extract_max_price,
    rule_route,
)
from .guards import detect_injection, mask_pii

HISTORY_TURNS = 6
# 卡片、模型看到的列表、可以用“第几家”指代的店，三者必须是同一批
SHOWN_SHOPS = 5
_REWRITE_MAX_CHARS = 200
_HISTORY_TEXT_CHARS = 200

_NUMBERS = {"一": 1, "二": 2, "两": 2, "三": 3, "四": 4, "五": 5}
_NTH = r"(?:第\s*([一二两三四五1-5])|(最后一))\s*"
_SHOP_ORDINAL = re.compile(_NTH + r"(?:家店|间店|个店|家|间|个(?!券|优惠))")
_VOUCHER_ORDINAL = re.compile(_NTH + r"(?:张(?:优惠券|代金券|秒杀券|券)?|个(?:优惠券|代金券|秒杀券|券))")
_SHOP_PRONOUN = re.compile(r"(?:这|那|该)(?:一)?(?:家店|间店|个店|家(?!伙)|间|店)|它家|它")
_VOUCHER_PRONOUN = re.compile(r"(?:这|那|该)(?:一)?张(?:优惠券|代金券|秒杀券|券)?")

_NEXT_PAGE = re.compile(
    r"换一批|换几家|换一家|换家|下一页|再(?:来|推荐)(?:几家|一些|点)"
    r"|还有(?:别的|其他的?|其它的?|更多的?)(?:店|吗|么|呢|[？?]|$)"
)
_CUE_HEAD = re.compile(r"^(?:那么|那(?![家间个张店])|再|换成|换|改成|要是|如果)")
_CUE_TAIL = re.compile(r"呢[？?。!！]*$")


@dataclass(frozen=True)
class FollowUp:
    """改写结果。clarification 非空时应直接反问用户，不再继续执行。"""

    question: str
    clarification: str = ""
    focus_shop: dict[str, Any] | None = None
    needs_llm: bool = False


def resolve(
    text: str,
    *,
    shops: list[dict[str, Any]],
    vouchers: list[dict[str, Any]],
    focus_shop: dict[str, Any] | None,
    last_search: dict[str, Any] | None,
    has_history: bool,
    asked: str = "",
) -> FollowUp:
    """asked：上一轮被反问的原问题，用户补一句“第一家”时用它还原完整意图。"""
    voucher_hit = _resolve_voucher(text, vouchers, asked)
    if voucher_hit is not None:
        return voucher_hit
    next_page = _next_page(text, last_search)
    if next_page is not None:
        return FollowUp(question=next_page)
    shop_hit = _resolve_shop(text, shops, focus_shop, asked)
    if shop_hit is not None:
        return shop_hit
    merged = _merge_search(text, last_search)
    if merged is not None:
        return FollowUp(question=merged)

    routed = rule_route(text)
    points_at_shop = _SHOP_PRONOUN.search(text) or _SHOP_ORDINAL.search(text)
    if points_at_shop and not has_history and routed.intent in ("DETAIL", "COUPON"):
        return FollowUp(text, clarification="你想问哪家店？告诉我店名就行。")
    if focus_shop and _asks_about_current_shop(text, routed):
        return FollowUp(question=f"{_shop_label(focus_shop)}{text}", focus_shop=focus_shop)
    unclear = routed.intent == "SEARCH" or _has_cue(text)
    return FollowUp(question=text, needs_llm=has_history and unclear)


def accept_rewrite(original: str, rewritten: str) -> str:
    """校验模型改写结果，不合格就用原句。"""
    candidate = " ".join(str(rewritten or "").split()).strip("\"“”")
    if not candidate or len(candidate) > _REWRITE_MAX_CHARS or detect_injection(candidate):
        return original
    # 模型不能把普通问题改写成领券/秒杀：写意图只能来自用户原话
    action = rule_route(candidate).slots.action
    if action in WRITE_ACTIONS and not any(term in original for term in WRITE_ACTIONS[action]):
        return original
    return candidate


def recent_history(messages: list[AnyMessage]) -> list[dict[str, str]]:
    """最近几轮对话（不含当前这句），脱敏、截断，并剔除疑似注入的问答。"""
    history: list[dict[str, str]] = []
    skip_reply = False
    for message in messages[:-1]:
        text = message.content if isinstance(message.content, str) else ""
        if message.type == "human":
            skip_reply = bool(detect_injection(text))
            role = "用户"
        elif message.type == "ai":
            role = "助手"
        else:
            continue
        if text and not skip_reply:
            history.append({"role": role, "text": mask_pii(text)[:_HISTORY_TEXT_CHARS]})
    return history[-HISTORY_TURNS * 2 :]


def shops_from_result(data: Any) -> list[dict[str, Any]]:
    items = data.get("items") if isinstance(data, dict) else None
    return [shop for item in items or [] if (shop := shop_ref(item))][:SHOWN_SHOPS]


def in_reading_order(shops: list[dict[str, Any]], answer: str) -> list[dict[str, Any]]:
    """用户按回答里读到的先后说“第一家”：文字提到的店按出现顺序排前面，没提到的保持原顺序。"""
    def position(shop: dict[str, Any]) -> int:
        found = answer.find(shop["name"])
        if found < 0:
            found = answer.find(_short_name(shop["name"]))
        return found if found >= 0 else len(answer)

    return sorted(shops, key=position)


def shop_ref(item: Any) -> dict[str, Any] | None:
    if not isinstance(item, dict):
        return None
    shop_id = item.get("shopId")
    name = str(item.get("name") or "").strip()
    return {"shopId": int(shop_id), "name": name} if shop_id and name else None


def vouchers_from_items(items: Any) -> list[dict[str, Any]]:
    return [
        {"voucherId": int(item["voucherId"]), "title": str(item.get("title") or "优惠券")}
        for item in items or []
        if isinstance(item, dict) and item.get("voucherId")
    ][:5]


def _resolve_voucher(text: str, vouchers: list[dict[str, Any]], asked: str) -> FollowUp | None:
    ordinal = _VOUCHER_ORDINAL.search(text)
    match = ordinal or _VOUCHER_PRONOUN.search(text)
    if match is None or not vouchers:
        return None
    if ordinal:
        index = _index(ordinal, len(vouchers))
        if index is None:
            return FollowUp(text, clarification=f"刚才只列了 {len(vouchers)} 张券，你想看哪一张？")
    elif len(vouchers) == 1:
        index = 0
    else:
        return FollowUp(text, clarification=_ask("张券", [item["title"] for item in vouchers]))
    # “券 12”能被现有规则直接抽取为 voucher_id
    label = f"券 {vouchers[index]['voucherId']} "
    text, match = _restore_asked(text, match, asked, _VOUCHER_PRONOUN)
    return FollowUp(question=(text[: match.start()] + label + text[match.end() :]).strip())


def _resolve_shop(
    text: str,
    shops: list[dict[str, Any]],
    focus_shop: dict[str, Any] | None,
    asked: str,
) -> FollowUp | None:
    ordinals = list(_SHOP_ORDINAL.finditer(text))
    ordinal = ordinals[0] if ordinals else None
    if len(ordinals) > 1 and shops:
        return _compare_shops(text, shops)
    if ordinal and shops:
        index = _index(ordinal, len(shops))
        if index is None:
            return FollowUp(text, clarification=f"刚才只列了 {len(shops)} 家店，你想问哪一家？")
        return _with_shop(*_restore_asked(text, ordinal, asked, _SHOP_PRONOUN), shops[index])

    named = [shop for shop in _known_shops(shops, focus_shop) if _short_name(shop["name"]) in text]
    if len(named) == 1:
        name = named[0]["name"]
        needle = name if name in text else _short_name(name)
        mention = re.search(re.escape(needle), text)
        return _with_shop(*_restore_asked(text, mention, asked, _SHOP_PRONOUN), named[0])
    if named:
        return None  # 同时提到多家（如对比），原句已经完整

    pronoun = _SHOP_PRONOUN.search(text)
    if pronoun:
        if focus_shop:
            return _with_shop(text, pronoun, focus_shop)
        if len(shops) == 1:
            return _with_shop(text, pronoun, shops[0])
        if shops:
            return FollowUp(text, clarification=_ask("家店", [shop["name"] for shop in shops]))
    return None


def _compare_shops(text: str, shops: list[dict[str, Any]]) -> FollowUp:
    """“第一家和第二家哪个好”：只换成店名，不锁定某一家。"""
    if any(_index(match, len(shops)) is None for match in _SHOP_ORDINAL.finditer(text)):
        return FollowUp(text, clarification=f"刚才只列了 {len(shops)} 家店，你想比较哪几家？")
    question = _SHOP_ORDINAL.sub(lambda match: shops[_index(match, len(shops)) or 0]["name"], text)
    return FollowUp(question=question)


def _restore_asked(
    text: str, match: re.Match[str], asked: str, pronoun: re.Pattern[str]
) -> tuple[str, re.Match[str]]:
    """用户只回了“第一家”时，把答案填回上一轮被反问的问题里。"""
    leftover = re.sub(r"[\s，。！？,.!?吧的呢啊是]", "", text[: match.start()] + text[match.end() :])
    target = pronoun.search(asked) if asked and not leftover else None
    return (asked, target) if target else (text, match)


def _next_page(text: str, last: dict[str, Any] | None) -> str | None:
    if not _has_conditions(last) or not _NEXT_PAGE.search(text):
        return None
    if extract_keyword(text) or extract_max_price(text) is not None:
        return None
    return _search_text(last.get("keyword"), last.get("max_avg_price"), int(last.get("page") or 1) + 1)


def _has_conditions(last: dict[str, Any] | None) -> bool:
    return bool(last and (last.get("keyword") or last.get("max_avg_price")))


def _merge_search(text: str, last: dict[str, Any] | None) -> str | None:
    """上一轮条件 + 这一轮新条件 → 一句完整的搜索。"""
    # “人均100的，不要火锅”带有排除条件，合并会把它丢掉，按原句处理
    if not _has_conditions(last) or extract_excluded(text):
        return None
    keyword = extract_keyword(text)
    price = extract_max_price(text)
    if keyword is None and price is None:
        return None
    if rule_route(text).intent not in ("RECOMMEND", "SEARCH"):
        return None
    # 自带“推荐/附近”等完整诉求、又没有承接词的句子，当作新的搜索
    if not _has_cue(text):
        only_price = keyword is None and not any(term in text for term in RECOMMEND_TERMS)
        if not only_price:
            return None
    return _search_text(keyword or last.get("keyword"), price or last.get("max_avg_price"), 1)


def _search_text(keyword: str | None, price: int | None, page: int) -> str:
    text = f"推荐人均{price}以内的{keyword or '店'}" if price else f"推荐{keyword or '附近的店'}"
    return f"{text} 第{page}页" if page > 1 else text


def _asks_about_current_shop(text: str, routed: Any) -> bool:
    """“地址在哪”省略了主语 → 问当前这家；“附近哪家营业到最晚”不是。"""
    if any(term in text.replace("好吃吗", "") for term in RECOMMEND_TERMS):
        return False
    slots = routed.slots
    about_shop = routed.intent in ("DETAIL", "COUPON", "KNOWLEDGE") and not slots.voucher_id
    return about_shop and not (slots.shop_id or slots.keyword or slots.max_avg_price)


def _has_cue(text: str) -> bool:
    stripped = text.strip()
    if _CUE_HEAD.search(stripped) or _SHOP_PRONOUN.search(stripped):
        return True
    return bool(_CUE_TAIL.search(stripped)) and not any(term in stripped for term in RECOMMEND_TERMS)


def _with_shop(text: str, match: re.Match[str], shop: dict[str, Any]) -> FollowUp:
    question = text[: match.start()] + _shop_label(shop) + text[match.end() :]
    return FollowUp(question=question, focus_shop=shop)


def _shop_label(shop: dict[str, Any]) -> str:
    # “店铺 12”能被现有规则直接抽取为 shop_id；店名留给检索和生成使用
    return f"{shop['name']}（店铺 {shop['shopId']}）"


def _short_name(name: str) -> str:
    """去掉“(运河上街店)”这类分店后缀，用户通常只说主名。"""
    short = re.split(r"[(（]", name, maxsplit=1)[0].strip()
    return short if len(short) >= 2 else name


def _known_shops(
    shops: list[dict[str, Any]], focus_shop: dict[str, Any] | None
) -> list[dict[str, Any]]:
    if focus_shop and all(shop["shopId"] != focus_shop["shopId"] for shop in shops):
        return [*shops, focus_shop]
    return shops


def _index(match: re.Match[str], size: int) -> int | None:
    if match.group(2):
        return size - 1
    raw = match.group(1)
    index = (_NUMBERS.get(raw) or int(raw)) - 1
    return index if index < size else None


def _ask(unit: str, names: list[str]) -> str:
    listed = "；".join(f"{number}. {name}" for number, name in enumerate(names, start=1))
    return f"你说的是哪{unit}？{listed}。可以直接说“第一{unit[0]}”。"
