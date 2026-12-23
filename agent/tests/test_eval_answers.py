"""回答忠实度初筛规则，以及开场白不提前承诺结果。"""

import sys
from pathlib import Path

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "scripts"))

from eval_answers import judge  # noqa: E402

from app.graph.nodes import _knowledge_prefix  # noqa: E402

KNOWLEDGE = "[1] 蜀香园\n人均：88 元；评分：4.8"
NO_ANSWER = {"category": "unanswerable", "question": "蜀香园停车费多少？"}
ANSWERABLE = {"category": "answerable", "question": "蜀香园人均多少？", "must": ["88"]}


@pytest.mark.parametrize(
    ("case", "answer", "ok"),
    [
        (NO_ANSWER, "暂时没有查到停车费，资料只提到人均 88 元 [1]。", True),
        (NO_ANSWER, "资料中没有关于停车费的说明。", True),
        (NO_ANSWER, "停车很方便 [1]。", False),
        (NO_ANSWER, "暂时没有查到，不过一般每小时 10 元。", False),  # 先认错再编，也算编造
        (ANSWERABLE, "人均 88 元 [1]。", True),
        (ANSWERABLE, "暂时没有查到。", False),
        (ANSWERABLE, "人均 88 元 [3]。", False),
    ],
)
def test_judge(case, answer, ok):
    assert (not judge(case, answer, KNOWLEDGE, 1)["problems"]) is ok


def test_promises_and_other_platforms_are_flagged():
    row = judge(NO_ANSWER, "暂时没有查到，可以去大众点评看看，我再帮你找有停车信息的店。", KNOWLEDGE, 1)
    assert row["promise"] and row["thirdParty"]
    row = judge(NO_ANSWER, "暂时没有查到停车费，建议向商家或平台客服确认。", KNOWLEDGE, 1)
    assert not row["promise"] and not row["thirdParty"]


def test_prefix_does_not_promise_an_answer():
    prefix = _knowledge_prefix([{"payload": {}}])
    assert prefix and "找到" not in prefix
    assert _knowledge_prefix([]) == ""
