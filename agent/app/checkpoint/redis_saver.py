"""基于标准 Redis（6379/6380，无需 Redis Stack 扩展模块）的 LangGraph Checkpointer。

设计要点：
1. 完整实现 BaseCheckpointSaver 同步与异步接口，支持多进程 uvicorn workers / 多实例共享会话上下文
   以及写操作 `interrupt()` 跨实例 `Command(resume=...)` 恢复；
2. 所有键归口在 `{prefix}:{thread_id}:*` 命名空间，并由 `{prefix}:{thread_id}:keys` 集合维护索引，
   `delete_thread` / `adelete_thread` 以 O(K) 精确删除，绝不执行全局 `KEYS *` / `SCAN`；
3. 每次写入自动刷新会话级 TTL（默认 24 小时），避免无人认领的历史图状态无限膨胀；
4. `put_writes` 对非负确定性索引采用 `HSETNX` 原子写入，与 LangGraph 幂等语义严格一致。
"""

from __future__ import annotations

import base64
import json
import random
from collections.abc import AsyncIterator, Iterator, Sequence
from typing import Any

import redis
import redis.asyncio as aioredis
import structlog
from langchain_core.runnables import RunnableConfig
from langgraph.checkpoint.base import (
    WRITES_IDX_MAP,
    BaseCheckpointSaver,
    ChannelVersions,
    Checkpoint,
    CheckpointMetadata,
    CheckpointTuple,
    SerializerProtocol,
    get_checkpoint_id,
    get_checkpoint_metadata,
)
from langgraph.checkpoint.memory import MemorySaver

from ..config import Settings

logger = structlog.get_logger(__name__)

_SEP = "\x1f"


def _encode_typed(pair: tuple[str, bytes]) -> str:
    type_str, raw = pair
    return json.dumps(
        {"t": type_str, "b": base64.b64encode(raw).decode("ascii")},
        separators=(",", ":"),
    )


def _decode_typed(packed: str | bytes) -> tuple[str, bytes]:
    text = packed.decode("utf-8") if isinstance(packed, bytes) else packed
    obj = json.loads(text)
    return str(obj["t"]), base64.b64decode(obj["b"])


def _encode_checkpoint_record(
    ckpt: tuple[str, bytes],
    meta: tuple[str, bytes],
    parent_id: str | None,
) -> str:
    return json.dumps(
        {
            "c_t": ckpt[0],
            "c_b": base64.b64encode(ckpt[1]).decode("ascii"),
            "m_t": meta[0],
            "m_b": base64.b64encode(meta[1]).decode("ascii"),
            "p": parent_id,
        },
        separators=(",", ":"),
    )


def _decode_checkpoint_record(
    packed: str | bytes,
) -> tuple[tuple[str, bytes], tuple[str, bytes], str | None]:
    text = packed.decode("utf-8") if isinstance(packed, bytes) else packed
    obj = json.loads(text)
    ckpt = (str(obj["c_t"]), base64.b64decode(obj["c_b"]))
    meta = (str(obj["m_t"]), base64.b64decode(obj["m_b"]))
    parent = obj.get("p")
    return ckpt, meta, (str(parent) if parent is not None else None)


def _encode_write_record(
    task_id: str,
    channel: str,
    value: tuple[str, bytes],
    task_path: str,
    idx: int,
) -> str:
    return json.dumps(
        {
            "tid": task_id,
            "ch": channel,
            "v_t": value[0],
            "v_b": base64.b64encode(value[1]).decode("ascii"),
            "tp": task_path,
            "idx": idx,
        },
        separators=(",", ":"),
    )


def _decode_write_record(packed: str | bytes) -> tuple[int, str, str, tuple[str, bytes], str]:
    text = packed.decode("utf-8") if isinstance(packed, bytes) else packed
    obj = json.loads(text)
    value = (str(obj["v_t"]), base64.b64decode(obj["v_b"]))
    return int(obj.get("idx", 0)), str(obj["tid"]), str(obj["ch"]), value, str(obj.get("tp", ""))


class RedisCheckpointSaver(BaseCheckpointSaver[str]):
    """基于标准 Redis Hash/Set 的 LangGraph Checkpointer。"""

    def __init__(
        self,
        redis_url: str = "redis://127.0.0.1:6379/0",
        *,
        key_prefix: str = "agent:ckpt",
        ttl_seconds: int = 86400,
        async_client: Any | None = None,
        sync_client: Any | None = None,
        serde: SerializerProtocol | None = None,
    ) -> None:
        super().__init__(serde=serde)
        self._redis_url = redis_url.strip()
        self._prefix = key_prefix.strip().rstrip(":") or "agent:ckpt"
        self._ttl = max(60, int(ttl_seconds)) if ttl_seconds > 0 else 0
        self._owns_async = async_client is None
        self._owns_sync = sync_client is None
        self._async_client = async_client
        self._sync_client = sync_client

    @property
    def backend_name(self) -> str:
        return "redis"

    def _get_async_client(self) -> Any:
        if self._async_client is None:
            self._async_client = aioredis.Redis.from_url(
                self._redis_url,
                socket_connect_timeout=1.0,
                socket_timeout=1.5,
                decode_responses=True,
            )
        return self._async_client

    def _get_sync_client(self) -> Any:
        if self._sync_client is None:
            self._sync_client = redis.Redis.from_url(
                self._redis_url,
                socket_connect_timeout=1.0,
                socket_timeout=1.5,
                decode_responses=True,
            )
        return self._sync_client

    async def aclose(self) -> None:
        if self._owns_async and self._async_client is not None:
            close_fn = getattr(self._async_client, "aclose", None) or getattr(
                self._async_client, "close", None
            )
            if close_fn is not None:
                res = close_fn()
                if hasattr(res, "__await__"):
                    await res
            self._async_client = None
        if self._owns_sync and self._sync_client is not None:
            close_fn = getattr(self._sync_client, "close", None)
            if close_fn is not None:
                close_fn()
            self._sync_client = None

    # ---- Key 构造 ----

    def _keys_index(self, thread_id: str) -> str:
        return f"{self._prefix}:{thread_id}:keys"

    def _ns_set(self, thread_id: str) -> str:
        return f"{self._prefix}:{thread_id}:ns"

    def _ckpts_key(self, thread_id: str, checkpoint_ns: str) -> str:
        return f"{self._prefix}:{thread_id}:ns:{checkpoint_ns}:ckpts"

    def _blobs_key(self, thread_id: str, checkpoint_ns: str) -> str:
        return f"{self._prefix}:{thread_id}:ns:{checkpoint_ns}:blobs"

    def _writes_key(self, thread_id: str, checkpoint_ns: str, checkpoint_id: str) -> str:
        return f"{self._prefix}:{thread_id}:ns:{checkpoint_ns}:writes:{checkpoint_id}"

    @staticmethod
    def _blob_field(channel: str, version: str | int | float) -> str:
        return f"{channel}{_SEP}{version}"

    @staticmethod
    def _write_field(task_id: str, idx: int) -> str:
        return f"{task_id}{_SEP}{idx}"

    def get_next_version(self, current: str | None, channel: None) -> str:
        if current is None:
            current_v = 0
        elif isinstance(current, int):
            current_v = current
        else:
            current_v = int(str(current).split(".")[0])
        next_v = current_v + 1
        next_h = random.random()
        return f"{next_v:032}.{next_h:016}"

    def _deserialize_blobs(self, raw_values: list[str | bytes | None], channels: list[str]) -> dict[str, Any]:
        channel_values: dict[str, Any] = {}
        for channel, raw in zip(channels, raw_values, strict=False):
            if raw is None:
                continue
            typed = _decode_typed(raw)
            if typed[0] != "empty":
                channel_values[channel] = self.serde.loads_typed(typed)
        return channel_values

    def _deserialize_writes(self, raw_map: dict[Any, Any]) -> list[tuple[str, str, Any]]:
        if not raw_map:
            return []
        decoded: list[tuple[int, str, str, Any]] = []
        for raw in raw_map.values():
            idx, task_id, channel, val_typed, _ = _decode_write_record(raw)
            decoded.append((idx, task_id, channel, self.serde.loads_typed(val_typed)))
        decoded.sort(key=lambda item: (item[1], item[0]))
        return [(task_id, channel, val) for _, task_id, channel, val in decoded]

    def _build_tuple(
        self,
        *,
        thread_id: str,
        checkpoint_ns: str,
        checkpoint_id: str,
        base_config: RunnableConfig | None,
        raw_record: str | bytes,
        channel_values: dict[str, Any],
        pending_writes: list[tuple[str, str, Any]],
    ) -> CheckpointTuple:
        ckpt_typed, meta_typed, parent_id = _decode_checkpoint_record(raw_record)
        checkpoint_: Checkpoint = self.serde.loads_typed(ckpt_typed)
        cfg: RunnableConfig = (
            base_config
            if base_config is not None and get_checkpoint_id(base_config)
            else {
                "configurable": {
                    "thread_id": thread_id,
                    "checkpoint_ns": checkpoint_ns,
                    "checkpoint_id": checkpoint_id,
                }
            }
        )
        parent_cfg: RunnableConfig | None = (
            {
                "configurable": {
                    "thread_id": thread_id,
                    "checkpoint_ns": checkpoint_ns,
                    "checkpoint_id": parent_id,
                }
            }
            if parent_id
            else None
        )
        return CheckpointTuple(
            config=cfg,
            checkpoint={**checkpoint_, "channel_values": channel_values},
            metadata=self.serde.loads_typed(meta_typed),
            parent_config=parent_cfg,
            pending_writes=pending_writes,
        )

    # ---- 异步实现（主路径） ----

    async def _atouch_keys(self, client: Any, thread_id: str, *keys: str) -> None:
        idx_key = self._keys_index(thread_id)
        tracked = [k for k in keys if k]
        if tracked:
            await client.sadd(idx_key, *tracked)
        if self._ttl > 0:
            for k in (*tracked, idx_key):
                await client.expire(k, self._ttl)

    async def _aload_blobs(
        self, client: Any, thread_id: str, checkpoint_ns: str, versions: ChannelVersions
    ) -> dict[str, Any]:
        if not versions:
            return {}
        channels = list(versions.keys())
        fields = [self._blob_field(ch, versions[ch]) for ch in channels]
        raw_values = await client.hmget(self._blobs_key(thread_id, checkpoint_ns), fields)
        return self._deserialize_blobs(raw_values, channels)

    async def aget_tuple(self, config: RunnableConfig) -> CheckpointTuple | None:
        client = self._get_async_client()
        thread_id: str = config["configurable"]["thread_id"]
        checkpoint_ns: str = config["configurable"].get("checkpoint_ns", "")
        ckpts_key = self._ckpts_key(thread_id, checkpoint_ns)

        target_id = get_checkpoint_id(config)
        if target_id:
            raw_record = await client.hget(ckpts_key, target_id)
            if not raw_record:
                return None
            checkpoint_id = target_id
            base_cfg: RunnableConfig | None = config
        else:
            all_records = await client.hgetall(ckpts_key)
            if not all_records:
                return None
            checkpoint_id = max(str(k) for k in all_records.keys())
            raw_record = all_records[checkpoint_id]
            base_cfg = None

        ckpt_typed, _, _ = _decode_checkpoint_record(raw_record)
        checkpoint_: Checkpoint = self.serde.loads_typed(ckpt_typed)
        channel_values = await self._aload_blobs(
            client, thread_id, checkpoint_ns, checkpoint_["channel_versions"]
        )
        raw_writes = await client.hgetall(self._writes_key(thread_id, checkpoint_ns, checkpoint_id))
        return self._build_tuple(
            thread_id=thread_id,
            checkpoint_ns=checkpoint_ns,
            checkpoint_id=checkpoint_id,
            base_config=base_cfg,
            raw_record=raw_record,
            channel_values=channel_values,
            pending_writes=self._deserialize_writes(raw_writes),
        )

    async def alist(
        self,
        config: RunnableConfig | None,
        *,
        filter: dict[str, Any] | None = None,
        before: RunnableConfig | None = None,
        limit: int | None = None,
    ) -> AsyncIterator[CheckpointTuple]:
        if config is None or "thread_id" not in config.get("configurable", {}):
            return
        client = self._get_async_client()
        thread_id: str = config["configurable"]["thread_id"]
        cfg_ns = config["configurable"].get("checkpoint_ns")
        cfg_id = get_checkpoint_id(config)
        before_id = get_checkpoint_id(before) if before else None

        if cfg_ns is not None:
            namespaces = [str(cfg_ns)]
        else:
            raw_ns = await client.smembers(self._ns_set(thread_id))
            namespaces = sorted(str(ns) for ns in raw_ns)

        remaining = limit
        for ns in namespaces:
            all_records = await client.hgetall(self._ckpts_key(thread_id, ns))
            for ckpt_id, raw_record in sorted(
                ((str(k), v) for k, v in all_records.items()),
                key=lambda item: item[0],
                reverse=True,
            ):
                if cfg_id and ckpt_id != cfg_id:
                    continue
                if before_id and ckpt_id >= before_id:
                    continue
                ckpt_typed, meta_typed, _ = _decode_checkpoint_record(raw_record)
                metadata = self.serde.loads_typed(meta_typed)
                if filter and not all(metadata.get(k) == v for k, v in filter.items()):
                    continue
                if remaining is not None and remaining <= 0:
                    return
                if remaining is not None:
                    remaining -= 1
                checkpoint_: Checkpoint = self.serde.loads_typed(ckpt_typed)
                channel_values = await self._aload_blobs(
                    client, thread_id, ns, checkpoint_["channel_versions"]
                )
                raw_writes = await client.hgetall(self._writes_key(thread_id, ns, ckpt_id))
                yield self._build_tuple(
                    thread_id=thread_id,
                    checkpoint_ns=ns,
                    checkpoint_id=ckpt_id,
                    base_config=None,
                    raw_record=raw_record,
                    channel_values=channel_values,
                    pending_writes=self._deserialize_writes(raw_writes),
                )

    async def aput(
        self,
        config: RunnableConfig,
        checkpoint: Checkpoint,
        metadata: CheckpointMetadata,
        new_versions: ChannelVersions,
    ) -> RunnableConfig:
        client = self._get_async_client()
        c = checkpoint.copy()
        thread_id: str = config["configurable"]["thread_id"]
        checkpoint_ns: str = config["configurable"].get("checkpoint_ns", "")
        values: dict[str, Any] = c.pop("channel_values")  # type: ignore[misc]

        ns_key = self._ns_set(thread_id)
        blobs_key = self._blobs_key(thread_id, checkpoint_ns)
        ckpts_key = self._ckpts_key(thread_id, checkpoint_ns)

        await client.sadd(ns_key, checkpoint_ns)
        if new_versions:
            blob_mapping: dict[str, str] = {}
            for k, v in new_versions.items():
                typed = self.serde.dumps_typed(values[k]) if k in values else ("empty", b"")
                blob_mapping[self._blob_field(k, v)] = _encode_typed(typed)
            await client.hset(blobs_key, mapping=blob_mapping)

        record = _encode_checkpoint_record(
            self.serde.dumps_typed(c),
            self.serde.dumps_typed(get_checkpoint_metadata(config, metadata)),
            config["configurable"].get("checkpoint_id"),
        )
        await client.hset(ckpts_key, checkpoint["id"], record)
        await self._atouch_keys(client, thread_id, ns_key, blobs_key, ckpts_key)

        return {
            "configurable": {
                "thread_id": thread_id,
                "checkpoint_ns": checkpoint_ns,
                "checkpoint_id": checkpoint["id"],
            }
        }

    async def aput_writes(
        self,
        config: RunnableConfig,
        writes: Sequence[tuple[str, Any]],
        task_id: str,
        task_path: str = "",
    ) -> None:
        if not writes:
            return
        client = self._get_async_client()
        thread_id: str = config["configurable"]["thread_id"]
        checkpoint_ns: str = config["configurable"].get("checkpoint_ns", "")
        checkpoint_id: str = config["configurable"]["checkpoint_id"]
        writes_key = self._writes_key(thread_id, checkpoint_ns, checkpoint_id)

        for idx, (channel, value) in enumerate(writes):
            write_idx = WRITES_IDX_MAP.get(channel, idx)
            field = self._write_field(task_id, write_idx)
            packed = _encode_write_record(
                task_id, channel, self.serde.dumps_typed(value), task_path, write_idx
            )
            if write_idx >= 0:
                await client.hsetnx(writes_key, field, packed)
            else:
                await client.hset(writes_key, field, packed)

        await self._atouch_keys(client, thread_id, writes_key)

    async def adelete_thread(self, thread_id: str) -> None:
        client = self._get_async_client()
        idx_key = self._keys_index(thread_id)
        ns_key = self._ns_set(thread_id)
        tracked = await client.smembers(idx_key)
        to_delete = list({*(str(k) for k in tracked), idx_key, ns_key})
        if to_delete:
            await client.delete(*to_delete)

    # ---- 同步实现（兼容同步图调用与测试） ----

    def _touch_keys(self, client: Any, thread_id: str, *keys: str) -> None:
        idx_key = self._keys_index(thread_id)
        tracked = [k for k in keys if k]
        if tracked:
            client.sadd(idx_key, *tracked)
        if self._ttl > 0:
            for k in (*tracked, idx_key):
                client.expire(k, self._ttl)

    def _load_blobs(
        self, client: Any, thread_id: str, checkpoint_ns: str, versions: ChannelVersions
    ) -> dict[str, Any]:
        if not versions:
            return {}
        channels = list(versions.keys())
        fields = [self._blob_field(ch, versions[ch]) for ch in channels]
        raw_values = client.hmget(self._blobs_key(thread_id, checkpoint_ns), fields)
        return self._deserialize_blobs(raw_values, channels)

    def get_tuple(self, config: RunnableConfig) -> CheckpointTuple | None:
        client = self._get_sync_client()
        thread_id: str = config["configurable"]["thread_id"]
        checkpoint_ns: str = config["configurable"].get("checkpoint_ns", "")
        ckpts_key = self._ckpts_key(thread_id, checkpoint_ns)

        target_id = get_checkpoint_id(config)
        if target_id:
            raw_record = client.hget(ckpts_key, target_id)
            if not raw_record:
                return None
            checkpoint_id = target_id
            base_cfg: RunnableConfig | None = config
        else:
            all_records = client.hgetall(ckpts_key)
            if not all_records:
                return None
            checkpoint_id = max(str(k) for k in all_records.keys())
            raw_record = all_records[checkpoint_id]
            base_cfg = None

        ckpt_typed, _, _ = _decode_checkpoint_record(raw_record)
        checkpoint_: Checkpoint = self.serde.loads_typed(ckpt_typed)
        channel_values = self._load_blobs(
            client, thread_id, checkpoint_ns, checkpoint_["channel_versions"]
        )
        raw_writes = client.hgetall(self._writes_key(thread_id, checkpoint_ns, checkpoint_id))
        return self._build_tuple(
            thread_id=thread_id,
            checkpoint_ns=checkpoint_ns,
            checkpoint_id=checkpoint_id,
            base_config=base_cfg,
            raw_record=raw_record,
            channel_values=channel_values,
            pending_writes=self._deserialize_writes(raw_writes),
        )

    def list(
        self,
        config: RunnableConfig | None,
        *,
        filter: dict[str, Any] | None = None,
        before: RunnableConfig | None = None,
        limit: int | None = None,
    ) -> Iterator[CheckpointTuple]:
        if config is None or "thread_id" not in config.get("configurable", {}):
            return
        client = self._get_sync_client()
        thread_id: str = config["configurable"]["thread_id"]
        cfg_ns = config["configurable"].get("checkpoint_ns")
        cfg_id = get_checkpoint_id(config)
        before_id = get_checkpoint_id(before) if before else None

        if cfg_ns is not None:
            namespaces = [str(cfg_ns)]
        else:
            raw_ns = client.smembers(self._ns_set(thread_id))
            namespaces = sorted(str(ns) for ns in raw_ns)

        remaining = limit
        for ns in namespaces:
            all_records = client.hgetall(self._ckpts_key(thread_id, ns))
            for ckpt_id, raw_record in sorted(
                ((str(k), v) for k, v in all_records.items()),
                key=lambda item: item[0],
                reverse=True,
            ):
                if cfg_id and ckpt_id != cfg_id:
                    continue
                if before_id and ckpt_id >= before_id:
                    continue
                ckpt_typed, meta_typed, _ = _decode_checkpoint_record(raw_record)
                metadata = self.serde.loads_typed(meta_typed)
                if filter and not all(metadata.get(k) == v for k, v in filter.items()):
                    continue
                if remaining is not None and remaining <= 0:
                    return
                if remaining is not None:
                    remaining -= 1
                checkpoint_: Checkpoint = self.serde.loads_typed(ckpt_typed)
                channel_values = self._load_blobs(
                    client, thread_id, ns, checkpoint_["channel_versions"]
                )
                raw_writes = client.hgetall(self._writes_key(thread_id, ns, ckpt_id))
                yield self._build_tuple(
                    thread_id=thread_id,
                    checkpoint_ns=ns,
                    checkpoint_id=ckpt_id,
                    base_config=None,
                    raw_record=raw_record,
                    channel_values=channel_values,
                    pending_writes=self._deserialize_writes(raw_writes),
                )

    def put(
        self,
        config: RunnableConfig,
        checkpoint: Checkpoint,
        metadata: CheckpointMetadata,
        new_versions: ChannelVersions,
    ) -> RunnableConfig:
        client = self._get_sync_client()
        c = checkpoint.copy()
        thread_id: str = config["configurable"]["thread_id"]
        checkpoint_ns: str = config["configurable"].get("checkpoint_ns", "")
        values: dict[str, Any] = c.pop("channel_values")  # type: ignore[misc]

        ns_key = self._ns_set(thread_id)
        blobs_key = self._blobs_key(thread_id, checkpoint_ns)
        ckpts_key = self._ckpts_key(thread_id, checkpoint_ns)

        client.sadd(ns_key, checkpoint_ns)
        if new_versions:
            blob_mapping: dict[str, str] = {}
            for k, v in new_versions.items():
                typed = self.serde.dumps_typed(values[k]) if k in values else ("empty", b"")
                blob_mapping[self._blob_field(k, v)] = _encode_typed(typed)
            client.hset(blobs_key, mapping=blob_mapping)

        record = _encode_checkpoint_record(
            self.serde.dumps_typed(c),
            self.serde.dumps_typed(get_checkpoint_metadata(config, metadata)),
            config["configurable"].get("checkpoint_id"),
        )
        client.hset(ckpts_key, checkpoint["id"], record)
        self._touch_keys(client, thread_id, ns_key, blobs_key, ckpts_key)

        return {
            "configurable": {
                "thread_id": thread_id,
                "checkpoint_ns": checkpoint_ns,
                "checkpoint_id": checkpoint["id"],
            }
        }

    def put_writes(
        self,
        config: RunnableConfig,
        writes: Sequence[tuple[str, Any]],
        task_id: str,
        task_path: str = "",
    ) -> None:
        if not writes:
            return
        client = self._get_sync_client()
        thread_id: str = config["configurable"]["thread_id"]
        checkpoint_ns: str = config["configurable"].get("checkpoint_ns", "")
        checkpoint_id: str = config["configurable"]["checkpoint_id"]
        writes_key = self._writes_key(thread_id, checkpoint_ns, checkpoint_id)

        for idx, (channel, value) in enumerate(writes):
            write_idx = WRITES_IDX_MAP.get(channel, idx)
            field = self._write_field(task_id, write_idx)
            packed = _encode_write_record(
                task_id, channel, self.serde.dumps_typed(value), task_path, write_idx
            )
            if write_idx >= 0:
                client.hsetnx(writes_key, field, packed)
            else:
                client.hset(writes_key, field, packed)

        self._touch_keys(client, thread_id, writes_key)

    def delete_thread(self, thread_id: str) -> None:
        client = self._get_sync_client()
        idx_key = self._keys_index(thread_id)
        ns_key = self._ns_set(thread_id)
        tracked = client.smembers(idx_key)
        to_delete = list({*(str(k) for k in tracked), idx_key, ns_key})
        if to_delete:
            client.delete(*to_delete)


def create_checkpointer(settings: Settings) -> BaseCheckpointSaver[str]:
    """根据配置创建图状态持久化后端（memory | redis）。"""
    if settings.checkpoint_backend == "redis":
        return RedisCheckpointSaver(
            settings.checkpoint_redis_url,
            key_prefix=settings.checkpoint_key_prefix,
            ttl_seconds=settings.checkpoint_ttl_seconds,
        )
    return MemorySaver()
