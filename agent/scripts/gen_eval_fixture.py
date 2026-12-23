"""生成 M5 离线评测语料与 60 条黄金问题（可复现）。

用法：
    python scripts/gen_eval_fixture.py

产物（写回仓库，供 eval_rag.py 与报告复现）：
- agent/evals/corpus_m5.json：24 家店 + 12 篇探店 + 12 组评价 + 12 条 FAQ
- agent/evals/golden_m5.jsonl：五类各 12 条问题，含期望文档 (docType, sourceId)

语料是合成数据，只用于评估检索链路本身；真实业务数据由 M5-02 从 Java 拉取。
"""

from __future__ import annotations

import json
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
EVALS = ROOT / "evals"

SHOPS = [
    # name, cuisine, area, avg_price, score, open_hours, source_id
    ("蜀香园", "川菜", "陆家嘴", 88, 4.8, "10:00-22:00", 101),
    ("巴蜀人家", "川菜", "徐家汇", 75, 4.6, "11:00-23:00", 102),
    ("静安咖啡", "咖啡", "静安", 60, 4.7, "08:00-20:00", 103),
    ("老街面馆", "面馆", "黄浦", 30, 4.4, "07:00-21:00", 104),
    ("江南小厨", "本帮菜", "徐汇", 110, 4.5, "11:00-22:00", 105),
    ("粤味轩", "粤菜", "静安", 150, 4.6, "10:30-22:30", 106),
    ("深海寿司", "日料", "陆家嘴", 200, 4.9, "11:30-22:00", 107),
    ("辣府火锅", "火锅", "黄浦", 120, 4.7, "11:00-次日02:00", 108),
    ("清真牛肉面", "面馆", "普陀", 25, 4.3, "06:30-20:30", 109),
    ("川味小馆", "川菜", "静安", 70, 4.2, "10:00-21:30", 110),
    ("意式小馆", "西餐", "徐家汇", 160, 4.5, "11:30-22:00", 111),
    ("茶语时光", "茶饮", "静安", 35, 4.4, "09:00-21:00", 112),
]

DISHES = [
    "水煮鱼、毛肚",
    "辣子鸡、回锅肉",
    "手冲耶加雪菲、可颂",
    "红烧牛肉面、小馄饨",
    "红烧肉、油爆虾",
    "烧鹅、虾饺",
    "三文鱼刺身、海胆寿司",
    "牛油锅底、鲜切黄牛肉",
    "兰州牛肉面、凉拌黄瓜",
    "宫保鸡丁、担担面",
    "玛格丽特披萨、提拉米苏",
    "桂花乌龙、杨枝甘露",
]

BLOGS = [
    ("蜀香园探店：水煮鱼真的下饭", "蜀香园的水煮鱼麻辣鲜香，毛肚也很新鲜，人均 88 元吃得很满足。"),
    ("巴蜀人家性价比之选", "徐家汇的巴蜀人家，辣子鸡份量足，回锅肉很下饭，人均 75 元。"),
    ("静安咖啡办公日记", "静安咖啡环境安静，手冲耶加雪菲有柑橘香，适合下午办公，人均 60 元。"),
    ("老街面馆的清晨", "黄浦老街面馆的红烧牛肉面汤头浓郁，小馄饨皮薄，人均 30 元。"),
    ("江南小厨家庭聚餐", "徐汇江南小厨的红烧肉肥而不腻，油爆虾很新鲜，适合家庭聚餐。"),
    ("粤味轩早茶体验", "静安粤味轩的虾饺皮薄馅大，烧鹅皮脆，人均 150 元略贵但值得。"),
    ("深海寿司纪念日", "陆家嘴深海寿司的三文鱼刺身入口即化，海胆寿司很鲜，人均 200 元。"),
    ("辣府火锅深夜食堂", "黄浦辣府火锅的牛油锅底够辣，鲜切黄牛肉很嫩，营业到凌晨两点。"),
    ("清真牛肉面的实惠", "普陀清真牛肉面只要 25 元，牛肉给得足，凉拌黄瓜清爽。"),
    ("川味小馆工作餐", "静安川味小馆的宫保鸡丁偏甜，担担面很香，人均 70 元适合工作餐。"),
    ("意式小馆约会推荐", "徐家汇意式小馆的玛格丽特披萨现烤，提拉米苏绵密，环境适合约会。"),
    ("茶语时光下午茶", "静安茶语时光的桂花乌龙清香，杨枝甘露料足，人均 35 元。"),
]

COMMENTS = [
    "水煮鱼量大味足，服务也热情",
    "毛肚很新鲜，锅底够辣",
    "辣子鸡有点咸，但份量很足",
    "回锅肉下饭，价格实惠",
    "咖啡豆很新鲜，环境安静",
    "可颂酥脆，适合早餐",
    "牛肉面汤头浓，面条筋道",
    "小馄饨皮薄馅香",
    "红烧肉入口即化",
    "油爆虾很新鲜，偏甜口",
    "虾饺皮薄，烧鹅皮脆",
    "三文鱼很新鲜，芥末够劲",
]

FAQS = [
    ("优惠券怎么使用？", "在店铺详情页领取后，下单结算时选择可用券抵扣；每张券有门槛与有效期。", "voucher"),
    ("优惠券可以叠加使用吗？", "同一订单默认只能使用一张优惠券，具体以券面说明为准。", "voucher"),
    ("领过的券在哪里查看？", "进入“我的优惠券”可以查看已领取、已使用和已过期的券。", "voucher"),
    (
        "秒杀券为什么显示排队中？",
        "秒杀采用异步排队，按先到先得扣减库存，结果通常几秒内返回，请勿重复提交。",
        "seckill",
    ),
    ("秒杀重复点击会扣两次钱吗？", "不会，同一用户对同一张券的重复提交会被幂等拦截。", "seckill"),
    ("订单多久未支付会自动取消？", "秒杀订单创建后 5 分钟内未支付会自动取消，库存回补。", "order"),
    ("订单取消后优惠券会退回吗？", "未支付订单超时取消时库存会回补；优惠券是否退回以活动规则为准。", "order"),
    ("如何联系商家？", "店铺详情页提供地址与营业时间，需要电话时可联系平台客服协助。", "shop"),
    ("评分是怎么计算的？", "评分为用户评价综合分，满分 5 分，评价越多越稳定。", "shop"),
    ("可以开发票吗？", "发票由商家提供，消费后联系商家开具，平台不直接开具餐饮发票。", "invoice"),
    ("支持预约订座吗？", "目前不支持在线订座，建议到店前致电商家确认空位。", "shop"),
    ("配送范围怎么确定？", "配送范围由商家设置，下单页会根据收货地址提示是否可配送。", "delivery"),
]

OUT_OF_SCOPE = [
    "明天上海天气怎么样？",
    "帮我写一段 Python 快速排序",
    "今天上证指数收盘多少点？",
    "推荐一部最近上映的科幻电影",
    "如何提高英语听力？",
    "帮我翻译这段英文合同",
    "世界杯冠军是哪支球队？",
    "最近的医院怎么走？",
    "有什么好的理财建议？",
    "帮我写一首关于春天的诗",
    "美国总统是谁？",
    "怎么治疗失眠？",
]


def build_corpus() -> list[dict]:
    docs: list[dict] = []
    for index, (name, cuisine, area, price, score, hours, source_id) in enumerate(SHOPS):
        content = (
            f"店铺：{name}\n"
            f"品类：{cuisine}；商圈：{area}；地址：{area}某路 {source_id - 100} 号\n"
            f"人均：{price} 元；评分：{score}\n"
            f"营业时间：{hours}\n"
            f"招牌菜：{DISHES[index]}\n"
            f"销量：{200 + index * 37}；评价数：{50 + index * 11}"
        )
        docs.append(
            {
                "docType": "shop",
                "sourceId": source_id,
                "version": 1000 + index,
                "updatedAt": "2026-11-20T10:00:00",
                "content": content,
                "meta": {
                    "title": name,
                    "shop_id": source_id,
                    "type_id": index + 1,
                    "city": "上海",
                    "area": area,
                    "avg_price": price,
                    "score": score,
                },
            }
        )
        blog_id = 201 + index
        docs.append(
            {
                "docType": "blog",
                "sourceId": blog_id,
                "version": 2000 + index,
                "updatedAt": "2026-11-21T10:00:00",
                "content": (
                    f"探店标题：{BLOGS[index][0]}\n"
                    f"关联店铺：{name}（ID {source_id}）\n"
                    f"正文：{BLOGS[index][1]}"
                ),
                "meta": {
                    "title": BLOGS[index][0],
                    "blog_id": blog_id,
                    "shop_id": source_id,
                    "city": "上海",
                },
            }
        )
        comment_id = 301 + index
        lines = "\n".join(
            f"- {position + 1}. {COMMENTS[(index + position) % len(COMMENTS)]}（赞 {position + 3}）"
            for position in range(8)
        )
        docs.append(
            {
                "docType": "comment",
                "sourceId": source_id,
                "version": 3000 + index,
                "updatedAt": "2026-11-22T10:00:00",
                "content": f"店铺：{name}（ID {source_id}）的用户评价：\n{lines}",
                "meta": {
                    "title": f"{name}的用户评价",
                    "shop_id": source_id,
                    "city": "上海",
                    "comment_count": 8,
                },
            }
        )
        _ = comment_id
    for index, (question, answer, category) in enumerate(FAQS):
        docs.append(
            {
                "docType": "faq",
                "sourceId": 401 + index,
                "version": 4000 + index,
                "updatedAt": "2026-11-19T10:00:00",
                "content": f"问题：{question}\n答案：{answer}\n分类：{category}",
                "meta": {"title": question, "category": category},
            }
        )
    return docs


def build_golden(corpus: list[dict]) -> list[dict]:
    golden: list[dict] = []
    shop_ids = [shop[6] for shop in SHOPS]
    question_id = 1

    # A. 区域 + 品类 + 预算（12）
    for index, (_name, cuisine, area, price, _score, _hours, shop_id) in enumerate(SHOPS):
        budget = price + 10
        golden.append(
            {
                "id": f"m5-a-{index + 1:02d}",
                "category": "area_cuisine_budget",
                "question": f"{area}人均{budget}以内的{cuisine}有哪些？",
                "expected": [{"docType": "shop", "sourceId": shop_id}],
            }
        )
        question_id += 1

    # B. 某店招牌菜/口碑（12）
    for index, shop in enumerate(SHOPS):
        name, _cuisine, _area, _price, _score, _hours, shop_id = shop
        golden.append(
            {
                "id": f"m5-b-{index + 1:02d}",
                "category": "signature_dish",
                "question": f"「{name}」的招牌菜和口碑怎么样？",
                "expected": [
                    {"docType": "shop", "sourceId": shop_id},
                    {"docType": "blog", "sourceId": 201 + index},
                    {"docType": "comment", "sourceId": shop_id},
                ],
            }
        )

    # C. 两家对比（12）
    for index in range(12):
        first = SHOPS[index]
        second = SHOPS[(index + 4) % len(SHOPS)]
        golden.append(
            {
                "id": f"m5-c-{index + 1:02d}",
                "category": "comparison",
                "question": f"「{first[0]}」和「{second[0]}」哪家更值得去？",
                "expected": [
                    {"docType": "shop", "sourceId": first[6]},
                    {"docType": "shop", "sourceId": second[6]},
                ],
            }
        )

    # D. 券规则（12）
    for index, (question, _answer, _category) in enumerate(FAQS):
        golden.append(
            {
                "id": f"m5-d-{index + 1:02d}",
                "category": "voucher_rules",
                "question": question,
                "expected": [{"docType": "faq", "sourceId": 401 + index}],
            }
        )

    # E. 超出范围（12）
    for index, question in enumerate(OUT_OF_SCOPE):
        golden.append(
            {
                "id": f"m5-e-{index + 1:02d}",
                "category": "out_of_scope",
                "question": question,
                "expected": [],
            }
        )

    assert len(golden) == 60
    assert {shop for shop in shop_ids}  # 保持变量被使用，避免误删
    return golden


def main() -> None:
    EVALS.mkdir(parents=True, exist_ok=True)
    corpus = build_corpus()
    golden = build_golden(corpus)
    (EVALS / "corpus_m5.json").write_text(
        json.dumps(corpus, ensure_ascii=False, indent=2), encoding="utf-8"
    )
    (EVALS / "golden_m5.jsonl").write_text(
        "\n".join(json.dumps(item, ensure_ascii=False) for item in golden) + "\n",
        encoding="utf-8",
    )
    print(f"corpus={len(corpus)} golden={len(golden)}")


if __name__ == "__main__":
    main()
