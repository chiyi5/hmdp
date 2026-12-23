"""跑通一次真实秒杀，并核对有没有超卖、重复下单。

在 agent 目录执行（先用 start-local.ps1 启动后端）：
    .\\.venv\\Scripts\\python.exe ..\\scripts\\local\\seckill_check.py                  30 人抢 10 张
    .\\.venv\\Scripts\\python.exe ..\\scripts\\local\\seckill_check.py --watch-cancel   再等约 6 分钟，验证不付款会退库存

过程：登录 → 建一张秒杀券 → 所有人同时抢，每人连点 3 下 → 等消息队列落单 → 核对 MySQL 与 Redis。
每个用户带不同的 X-Forwarded-For，模拟来自不同地址；否则会被“每个 IP 每秒 2 次”的限流挡住。
"""

from __future__ import annotations

import argparse
import asyncio
import getpass
import os
import statistics
import subprocess
import sys
import time
from collections import Counter
from datetime import datetime, timedelta

import httpx
import redis.asyncio as aioredis

ACTIVE = "(1,2,3)"  # 未支付、已支付、已核销


def query(password: str, sql: str) -> list[list[str]]:
    result = subprocess.run(
        ["mysql", "-uroot", "-h127.0.0.1", "-N", "-B", "hmpd", "-e", sql],
        env={**os.environ, "MYSQL_PWD": password}, capture_output=True, text=True, encoding="utf-8",
    )
    if result.returncode != 0:
        raise SystemExit(f"[失败] MySQL 查询失败：{result.stderr.strip()}")
    return [line.split("\t") for line in result.stdout.splitlines() if line]


async def login(client: httpx.AsyncClient, cache: aioredis.Redis, index: int) -> dict[str, str]:
    phone = f"1380000{index:04d}"
    (await client.post("/user/code", params={"phone": phone})).raise_for_status()
    code = await cache.get(f"login:code:{phone}")
    body = (await client.post("/user/login", json={"phone": phone, "code": code})).json()
    if not body.get("success"):
        raise SystemExit(f"[失败] {phone} 登录失败：{body.get('errorMsg')}")
    return {
        "authorization": f"Bearer {body['data']['accessToken']}",
        "X-Forwarded-For": f"10.0.{index // 250}.{index % 250 + 1}",
    }


async def create_voucher(client: httpx.AsyncClient, stock: int) -> int:
    now = datetime.now()
    body = (await client.post("/voucher/seckill", json={
        "shopId": 1, "title": f"秒杀测试 {now:%H%M%S}", "subTitle": "test", "rules": "test",
        "payValue": 100, "actualValue": 1000, "type": 1, "stock": stock,
        "beginTime": f"{now - timedelta(minutes=1):%Y-%m-%d %H:%M:%S}",
        "endTime": f"{now + timedelta(days=1):%Y-%m-%d %H:%M:%S}",
    })).json()
    if not body.get("success"):
        raise SystemExit(f"[失败] 建券失败：{body.get('errorMsg')}")
    return int(body["data"])


async def click(client: httpx.AsyncClient, headers: dict[str, str], voucher: int) -> dict:
    started = time.perf_counter()
    response = await client.post(f"/voucher-order/seckill/{voucher}", headers=headers)
    body = response.json()
    return {
        "ms": (time.perf_counter() - started) * 1000,
        "status": response.status_code,
        "requestId": (body.get("data") or {}).get("requestId"),
        "message": body.get("errorMsg"),
    }


async def wait_result(client: httpx.AsyncClient, headers: dict[str, str], request_id: str) -> str:
    """像前端一样轮询，直到不再排队。"""
    for _ in range(150):
        body = (await client.get(f"/voucher-order/result/{request_id}", headers=headers)).json()
        status = (body.get("data") or {}).get("status")
        if status not in ("QUEUED", "SENDING_UNKNOWN"):
            return str(status)
        await asyncio.sleep(0.2)
    return "TIMEOUT"


async def snapshot(password: str, cache: aioredis.Redis, voucher: int) -> dict[str, int]:
    orders, buyers = query(password, "SELECT COUNT(*), COUNT(DISTINCT user_id) FROM tb_voucher_order "
                                     f"WHERE voucher_id={voucher} AND status IN {ACTIVE}")[0]
    stock = query(password, f"SELECT stock FROM tb_seckill_voucher WHERE voucher_id={voucher}")[0][0]
    return {
        "orders": int(orders), "buyers": int(buyers), "mysql": int(stock),
        "redis": int(await cache.get(f"seckill:stock:{voucher}") or -1),
    }


def check(ok: bool, text: str) -> bool:
    print(f"   [{'通过' if ok else '不通过'}] {text}")
    return ok


async def run(args: argparse.Namespace, password: str) -> bool:
    cache = aioredis.Redis(host=args.vm_ip, port=6380, decode_responses=True)
    async with httpx.AsyncClient(base_url="http://127.0.0.1:8081", timeout=15, trust_env=False) as client:
        print(f"1. {args.users} 个用户登录")
        users = [await login(client, cache, index) for index in range(args.users)]
        voucher = await create_voucher(client, args.stock)
        print(f"2. 新建秒杀券 {voucher}，库存 {args.stock} 张")

        started = time.perf_counter()
        clicks = await asyncio.gather(*(click(client, user, voucher) for user in users for _ in range(3)))
        print(f"3. 所有人同时抢，每人连点 3 下，共 {len(clicks)} 次请求")
        for (status, message), count in Counter((row["status"], row["message"]) for row in clicks).most_common():
            print(f"   HTTP {status} {message or '已受理，返回排队号'}：{count} 次")
        winners: dict[int, set[str]] = {}
        for index, row in enumerate(clicks):
            if row["requestId"]:
                winners.setdefault(index // 3, set()).add(row["requestId"])
        delays = sorted(row["ms"] for row in clicks)
        print(f"   接口耗时：中位 {statistics.median(delays):.0f}ms，最慢 {delays[-1]:.0f}ms")

        results = await asyncio.gather(*(
            wait_result(client, users[index], request) for index, ids in winners.items() for request in ids
        ))
        elapsed = time.perf_counter() - started
        print(f"4. 消息队列处理完：{dict(Counter(results))}，从开抢到全部出结果 {elapsed:.1f} 秒")

        data = await snapshot(password, cache, voucher)
        expected = min(args.stock, args.users)
        print("5. 核对")
        passed = all([
            check(len(winners) == expected, f"抢到的人数 {len(winners)}，应为 {expected}"),
            check(all(len(ids) == 1 for ids in winners.values()), "同一个人连点，只拿到同一个排队号"),
            check(set(results) == {"CREATED"}, "抢到的请求全部变成订单"),
            check(data["orders"] == expected, f"MySQL 有效订单 {data['orders']} 张，没有超卖或少卖"),
            check(data["buyers"] == data["orders"], "一人一单，没有重复"),
            check(data["mysql"] == data["redis"] == args.stock - expected,
                  f"剩余库存：MySQL {data['mysql']}，Redis {data['redis']}，应为 {args.stock - expected}"),
        ])

        if args.watch_cancel and passed:
            print("6. 不付款，等订单超时取消（约 5 分钟，最多等 8 分钟）")
            begin = time.monotonic()
            while time.monotonic() - begin < 480:
                await asyncio.sleep(10)
                data = await snapshot(password, cache, voucher)
                if data["orders"] == 0 and data["redis"] == data["mysql"] == args.stock:
                    break
            print(f"   等了 {time.monotonic() - begin:.0f} 秒")
            passed = check(data["orders"] == 0, f"未付款订单已取消，剩 {data['orders']} 张有效订单") and passed
            passed = check(data["mysql"] == data["redis"] == args.stock,
                           f"库存已退回：MySQL {data['mysql']}，Redis {data['redis']}") and passed
    await cache.aclose()
    return passed


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--users", type=int, default=30)
    parser.add_argument("--stock", type=int, default=10)
    parser.add_argument("--vm-ip", default="192.168.100.128")
    parser.add_argument("--watch-cancel", action="store_true")
    args = parser.parse_args()
    password = os.environ.get("DB_PASSWORD") or getpass.getpass("MySQL root 密码（输入时不显示，不保存）：")
    query(password, "SELECT 1")
    try:
        passed = asyncio.run(run(args, password))
    except httpx.ConnectError:
        raise SystemExit("[失败] 连不上 Java（127.0.0.1:8081），先运行 start-local.ps1") from None
    print("\n===== 全部通过 =====" if passed else "\n===== 有不通过的项目，把上面的输出发给 Claude =====")
    sys.exit(0 if passed else 1)


if __name__ == "__main__":
    main()
