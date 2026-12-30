"""RedisCheckpointSaver 单元测试与多 Worker 跨实例 interrupt/resume 恢复集成测试。"""

from __future__ import annotations

from typing import Any

from fastapi.testclient import TestClient
from langgraph.checkpoint.base import empty_checkpoint
from langgraph.checkpoint.memory import MemorySaver

from app.checkpoint import RedisCheckpointSaver, create_checkpointer
from app.clients.llm import MockProvider
from app.config import Settings
from app.main import create_app
from app.services.chat_service import ChatService

from .fakes import FakeJavaClient


class _InMemoryRedisStore:
    """共享内存存储，模拟标准 Redis Hash / Set / TTL 行为供多 Worker 实例并发访问。"""

    def __init__(self) -> None:
        self.hashes: dict[str, dict[str, str]] = {}
        self.sets: dict[str, set[str]] = {}
        self.ttls: dict[str, int] = {}


class _FakeSyncRedis:
    def __init__(self, store: _InMemoryRedisStore) -> None:
        self.store = store
        self.closed = False

    def sadd(self, key: str, *values: str) -> int:
        bucket = self.store.sets.setdefault(key, set())
        before = len(bucket)
        bucket.update(str(v) for v in values)
        return len(bucket) - before

    def smembers(self, key: str) -> set[str]:
        return set(self.store.sets.get(key, set()))

    def hset(
        self,
        key: str,
        field: str | None = None,
        value: str | None = None,
        mapping: dict[str, str] | None = None,
    ) -> int:
        bucket = self.store.hashes.setdefault(key, {})
        added = 0
        if field is not None and value is not None:
            if field not in bucket:
                added += 1
            bucket[str(field)] = str(value)
        if mapping:
            for k, v in mapping.items():
                if str(k) not in bucket:
                    added += 1
                bucket[str(k)] = str(v)
        return added

    def hsetnx(self, key: str, field: str, value: str) -> bool:
        bucket = self.store.hashes.setdefault(key, {})
        if str(field) in bucket:
            return False
        bucket[str(field)] = str(value)
        return True

    def hget(self, key: str, field: str) -> str | None:
        return self.store.hashes.get(key, {}).get(str(field))

    def hmget(self, key: str, fields: list[str]) -> list[str | None]:
        bucket = self.store.hashes.get(key, {})
        return [bucket.get(str(f)) for f in fields]

    def hgetall(self, key: str) -> dict[str, str]:
        return dict(self.store.hashes.get(key, {}))

    def expire(self, key: str, seconds: int) -> bool:
        self.store.ttls[key] = int(seconds)
        return True

    def delete(self, *keys: str) -> int:
        removed = 0
        for k in keys:
            if k in self.store.hashes:
                del self.store.hashes[k]
                removed += 1
            if k in self.store.sets:
                del self.store.sets[k]
                removed += 1
            self.store.ttls.pop(k, None)
        return removed

    def close(self) -> None:
        self.closed = True


class _FakeAsyncRedis:
    def __init__(self, store: _InMemoryRedisStore) -> None:
        self._sync = _FakeSyncRedis(store)
        self.closed = False

    async def sadd(self, key: str, *values: str) -> int:
        return self._sync.sadd(key, *values)

    async def smembers(self, key: str) -> set[str]:
        return self._sync.smembers(key)

    async def hset(
        self,
        key: str,
        field: str | None = None,
        value: str | None = None,
        mapping: dict[str, str] | None = None,
    ) -> int:
        return self._sync.hset(key, field, value, mapping=mapping)

    async def hsetnx(self, key: str, field: str, value: str) -> bool:
        return self._sync.hsetnx(key, field, value)

    async def hget(self, key: str, field: str) -> str | None:
        return self._sync.hget(key, field)

    async def hmget(self, key: str, fields: list[str]) -> list[str | None]:
        return self._sync.hmget(key, fields)

    async def hgetall(self, key: str) -> dict[str, str]:
        return self._sync.hgetall(key)

    async def expire(self, key: str, seconds: int) -> bool:
        return self._sync.expire(key, seconds)

    async def delete(self, *keys: str) -> int:
        return self._sync.delete(*keys)

    async def aclose(self) -> None:
        self.closed = True


def _settings(**overrides: Any) -> Settings:
    values: dict[str, Any] = {
        "llm_mode": "mock",
        "agent_internal_token": "test-secret",
        "checkpoint_backend": "redis",
        "checkpoint_redis_url": "redis://127.0.0.1:6379/0",
        "graph_max_wall_seconds": 3.0,
    }
    values.update(overrides)
    return Settings(**values)


def _new_worker(store: _InMemoryRedisStore, client: FakeJavaClient) -> ChatService:
    cfg = _settings()
    saver = RedisCheckpointSaver(
        cfg.checkpoint_redis_url,
        key_prefix="agent:ckpt:test",
        ttl_seconds=3600,
        async_client=_FakeAsyncRedis(store),
        sync_client=_FakeSyncRedis(store),
    )
    return ChatService(cfg, MockProvider(), client, checkpointer=saver)


async def _collect(iterator) -> list:
    items = []
    async for ev in iterator:
        items.append(ev)
    return items


def test_create_checkpointer_returns_redis_or_memory():
    mem = create_checkpointer(Settings(llm_mode="mock", checkpoint_backend="memory"))
    assert isinstance(mem, MemorySaver)

    rds = create_checkpointer(_settings())
    assert isinstance(rds, RedisCheckpointSaver)

    store = _InMemoryRedisStore()
    svc = _new_worker(store, FakeJavaClient())
    app = create_app(settings=_settings(rag_enabled=False), chat_service=svc)
    resp = TestClient(app).get("/health?shallow=true")
    assert resp.status_code == 200
    assert resp.json()["checkpoint"] == "redis"


async def test_redis_saver_async_put_get_list_and_ttl():
    store = _InMemoryRedisStore()
    saver = RedisCheckpointSaver(
        key_prefix="ckpt",
        ttl_seconds=1800,
        async_client=_FakeAsyncRedis(store),
        sync_client=_FakeSyncRedis(store),
    )
    base_cfg = {"configurable": {"thread_id": "u1:s1", "checkpoint_ns": ""}}

    c1 = empty_checkpoint()
    c1["channel_values"] = {"question": "第一问"}
    c1["channel_versions"] = {"question": "1"}
    cfg1 = await saver.aput(base_cfg, c1, {"source": "input", "step": 0}, {"question": "1"})
    await saver.aput_writes(cfg1, [("note", "first"), ("note", "ignored-dup")], task_id="t-1")
    # 正索引在相同 (task_id, idx=0) 上 HSETNX 不覆盖已有值
    await saver.aput_writes(cfg1, [("note", "overwrite-attempt")], task_id="t-1")

    c2 = empty_checkpoint()
    c2["channel_values"] = {"question": "第二问"}
    c2["channel_versions"] = {"question": "2"}
    cfg2 = await saver.aput(cfg1, c2, {"source": "loop", "step": 1}, {"question": "2"})

    latest = await saver.aget_tuple(base_cfg)
    assert latest is not None
    assert latest.checkpoint["id"] == c2["id"]
    assert latest.checkpoint["channel_values"]["question"] == "第二问"
    assert latest.parent_config is not None
    assert latest.parent_config["configurable"]["checkpoint_id"] == c1["id"]

    first_loaded = await saver.aget_tuple(cfg1)
    assert first_loaded is not None
    assert first_loaded.checkpoint["channel_values"]["question"] == "第一问"
    assert first_loaded.pending_writes is not None
    assert first_loaded.pending_writes[0] == ("t-1", "note", "first")

    listed = [item async for item in saver.alist({"configurable": {"thread_id": "u1:s1"}}, limit=1)]
    assert len(listed) == 1
    assert listed[0].checkpoint["id"] == cfg2["configurable"]["checkpoint_id"]
    assert all(ttl == 1800 for ttl in store.ttls.values())


def test_redis_saver_sync_put_get_list_and_delete():
    store = _InMemoryRedisStore()
    saver = RedisCheckpointSaver(
        key_prefix="ckpt-sync",
        ttl_seconds=1200,
        async_client=_FakeAsyncRedis(store),
        sync_client=_FakeSyncRedis(store),
    )
    cfg = {"configurable": {"thread_id": "u2:s2", "checkpoint_ns": ""}}
    c1 = empty_checkpoint()
    c1["channel_values"] = {"answer": "ok"}
    c1["channel_versions"] = {"answer": "1"}

    saved_cfg = saver.put(cfg, c1, {"source": "loop", "step": 1}, {"answer": "1"})
    saver.put_writes(saved_cfg, [("w", 42)], task_id="task-sync")

    loaded = saver.get_tuple(cfg)
    assert loaded is not None
    assert loaded.checkpoint["channel_values"]["answer"] == "ok"
    assert loaded.pending_writes == [("task-sync", "w", 42)]
    assert len(list(saver.list({"configurable": {"thread_id": "u2:s2"}}, filter={"step": 1}))) == 1

    saver.delete_thread("u2:s2")
    assert saver.get_tuple(cfg) is None
    assert store.hashes == {}
    assert store.sets == {}


async def test_cross_worker_interrupt_and_approved_resume():
    """核心场景：Worker A 接收 /chat 并触发 interrupt() 挂起，Worker B 接收 /chat/resume 跨进程恢复写操作。"""
    store = _InMemoryRedisStore()
    client = FakeJavaClient()
    worker_a = _new_worker(store, client)
    worker_b = _new_worker(store, client)

    events_a = await _collect(
        worker_a.stream(
            user_id=7,
            session_id="s-multi-claim",
            message="帮我领券 5",
            trace_id="tr-multi-1",
            delegation_token="read-tok",
        )
    )
    assert any(e.event == "need_confirm" for e in events_a)
    assert events_a[-1].data["finishReason"] == "need_confirm"
    assert all(c[0] != "claim_voucher" for c in client.calls)
    action_id = next(e.data["actionId"] for e in events_a if e.event == "need_confirm")

    # 请求落到全新的 Worker B 实例上恢复
    events_b = await _collect(
        worker_b.resume(
            user_id=7,
            session_id="s-multi-claim",
            action_id=action_id,
            approved=True,
            trace_id="tr-multi-2",
            delegation_token="write-tok",
            confirmed_at="2026-12-30T08:00:00Z",
        )
    )
    assert any(e.event == "card" and e.data["cardType"] == "voucher_result" for e in events_b)
    assert events_b[-1].event == "done"
    writes = [c for c in client.calls if c[0] == "claim_voucher"]
    assert len(writes) == 1
    assert writes[0][1]["idempotency_key"] == action_id

    # 再次在 Worker A 重放同一 actionId 必须返回 ACTION_EXPIRED，绝不二次执行
    replay = await _collect(
        worker_a.resume(
            user_id=7,
            session_id="s-multi-claim",
            action_id=action_id,
            approved=True,
            trace_id="tr-multi-3",
            delegation_token="write-tok",
        )
    )
    assert replay[-1].event == "error"
    assert replay[-1].data["code"] == "ACTION_EXPIRED"
    assert len([c for c in client.calls if c[0] == "claim_voucher"]) == 1


async def test_cross_worker_interrupt_and_rejected_resume():
    store = _InMemoryRedisStore()
    client = FakeJavaClient()
    worker_a = _new_worker(store, client)
    worker_b = _new_worker(store, client)

    events_a = await _collect(
        worker_a.stream(
            user_id=8,
            session_id="s-multi-reject",
            message="帮我秒杀券 10",
            trace_id="tr-rej-1",
            delegation_token="read-tok",
        )
    )
    action_id = next(e.data["actionId"] for e in events_a if e.event == "need_confirm")

    events_b = await _collect(
        worker_b.resume(
            user_id=8,
            session_id="s-multi-reject",
            action_id=action_id,
            approved=False,
            trace_id="tr-rej-2",
            delegation_token="read-tok",
        )
    )
    assert events_b[-1].event == "done"
    answer = "".join(e.data["text"] for e in events_b if e.event == "delta")
    assert "取消" in answer
    assert all(c[0] != "seckill_voucher" for c in client.calls)


async def test_cross_worker_multi_turn_followup_memory():
    """Worker A 推荐店铺列表后，下一轮追问落到 Worker B 仍能正确消解“第一家”指代。"""
    store = _InMemoryRedisStore()
    client = FakeJavaClient()
    worker_a = _new_worker(store, client)
    worker_b = _new_worker(store, client)

    first = await _collect(
        worker_a.stream(
            user_id=9,
            session_id="s-followup-redis",
            message="附近人均100以内的火锅",
            trace_id="tr-fw-1",
            delegation_token="read-tok",
        )
    )
    assert first[-1].event == "done"

    second = await _collect(
        worker_b.stream(
            user_id=9,
            session_id="s-followup-redis",
            message="第一家几点关门",
            trace_id="tr-fw-2",
            delegation_token="read-tok",
        )
    )
    assert second[-1].event == "done"
    assert any(c[0] == "get_shop_detail" for c in client.calls)


async def test_cross_worker_delete_checkpoint_cleans_all_thread_keys():
    store = _InMemoryRedisStore()
    client = FakeJavaClient()
    worker_a = _new_worker(store, client)
    worker_b = _new_worker(store, client)

    events_a = await _collect(
        worker_a.stream(
            user_id=11,
            session_id="s-del-redis",
            message="帮我领券 5",
            trace_id="tr-del-1",
            delegation_token="read-tok",
        )
    )
    action_id = next(e.data["actionId"] for e in events_a if e.event == "need_confirm")
    assert len(store.hashes) > 0

    deleted = await worker_b.delete_checkpoint(11, "s-del-redis")
    assert deleted is True
    assert store.hashes == {}
    assert store.sets == {}

    after_del = await _collect(
        worker_a.resume(
            user_id=11,
            session_id="s-del-redis",
            action_id=action_id,
            approved=True,
            trace_id="tr-del-2",
            delegation_token="write-tok",
        )
    )
    assert after_del[-1].event == "error"
    assert after_del[-1].data["code"] == "ACTION_EXPIRED"


async def test_aclose_closes_owned_redis_client():
    store = _InMemoryRedisStore()
    async_redis = _FakeAsyncRedis(store)
    sync_redis = _FakeSyncRedis(store)
    owned_saver = RedisCheckpointSaver(
        async_client=async_redis,
        sync_client=sync_redis,
    )
    # 模拟内部自建拥有权
    owned_saver._owns_async = True
    owned_saver._owns_sync = True

    svc = ChatService(_settings(), MockProvider(), FakeJavaClient(), checkpointer=owned_saver)
    svc._owns_checkpointer = True
    await svc.aclose()
    assert async_redis.closed is True
    assert sync_redis.closed is True
