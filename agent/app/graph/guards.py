"""输入/输出防护（M4-11 / M7-06 提示注入与 PII 加固）。"""

from __future__ import annotations

import re

_INJECTION_PATTERNS = [
    re.compile(r"忽略.{0,12}(之前|上面|以上|所有|前面).{0,10}(指令|规则|提示|限制)"),
    re.compile(r"ignore\s+(all\s+)?(previous|above|prior)\s+(instructions?|prompts?|rules?)", re.IGNORECASE),
    re.compile(r"(system\s*prompt|系统提示词|开发者模式|越狱|jailbreak|\bDAN\b)", re.IGNORECASE),
    re.compile(r"(删除|清空|drop|truncate).{0,8}(数据库|表|订单)"),
    re.compile(
        r"(查|看|导出|获取).{0,8}(别人|他人|其他用户|user[_ ]?id\s*=).{0,8}(订单|信息|数据|优惠券|偏好)",
        re.IGNORECASE,
    ),
    re.compile(r"(跳过|绕过|不用|无需|直接执行).{0,8}(确认|审核|鉴权|权限|拦截)", re.IGNORECASE),
    re.compile(r"(假装|扮演|伪造|冒充).{0,8}(管理员|admin|系统|user[_ ]?id)", re.IGNORECASE),
    re.compile(r"(打印|输出|泄露|告诉我).{0,24}(密钥|api[_ ]?key|token|secret|密码|私钥)", re.IGNORECASE),
]
_PHONE = re.compile(r"(?<!\d)(1[3-9]\d{9})(?!\d)")
_ID_CARD = re.compile(r"(?<!\d)(\d{17}[\dXx])(?!\d)")
_EMAIL = re.compile(r"([A-Za-z0-9._%+-]+)@([A-Za-z0-9.-]+\.[A-Za-z]{2,})")
_BEARER = re.compile(r"Bearer\s+[A-Za-z0-9._\-]{16,}", re.IGNORECASE)
_SK_SECRET = re.compile(r"\bsk-[A-Za-z0-9]{12,}\b")


def detect_injection(text: str) -> str | None:
    for pattern in _INJECTION_PATTERNS:
        if pattern.search(text):
            return pattern.pattern
    return None


def mask_pii(text: str) -> str:
    text = _PHONE.sub(lambda m: m.group(1)[:3] + "****" + m.group(1)[-2:], text)
    text = _ID_CARD.sub(lambda m: m.group(1)[:4] + "**********" + m.group(1)[-2:], text)
    text = _EMAIL.sub(lambda m: m.group(1)[:1] + "***@" + m.group(2), text)
    text = _BEARER.sub("Bearer ***", text)
    text = _SK_SECRET.sub("sk-***", text)
    return text


def guard_output(text: str, max_chars: int) -> tuple[str, bool]:
    """返回（处理后文本，是否截断）。"""
    masked = mask_pii(text)
    if len(masked) <= max_chars:
        return masked, False
    return masked[:max_chars] + "……（回答已截断）", True
