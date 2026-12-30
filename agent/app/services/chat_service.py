"""对话编排：把图执行与 interrupt() 恢复转换成 SSE 事件流（M4-13 + M6-07/11）。"""

from __future__ import annotations

import asyncio
import contextlib
import time
import uuid
from collections.abc import AsyncIterator
from typing import Any

import structlog
from langgraph.checkpoint.base import BaseCheckpointSaver
from langgraph.types import Command

from ..checkpoint import create_checkpointer
from ..clients.java_client import JavaToolClient
from ..clients.llm import LLMProvider
from ..config import Settings
from ..domain import AgentEvent, ChatMeta, TokenUsage
from ..graph.build import build_graph
from ..graph.nodes import AgentNodes
from ..graph.state import initial_state
from ..observability.metrics import get_metrics
from ..tools.registry import ToolRegistry
from .events import QueueEventSink

logger = structlog.get_logger(__name__)


class ChatService:
    def __init__(
        self,
        settings: Settings,
        llm: LLMProvider,
        client: JavaToolClient,
        graph: Any | None = None,
        rag: Any | None = None,
        checkpointer: BaseCheckpointSaver[str] | None = None,
    ) -> None:
        self._settings = settings
        self._llm = llm
        self._client = client
        self._rag = rag
        self._owns_checkpointer = checkpointer is None
        self._checkpointer = checkpointer if checkpointer is not None else create_checkpointer(settings)
        self._registry = ToolRegistry(client, default_timeout=settings.tool_timeout_seconds)
        self._graph = graph or build_graph(
            AgentNodes(llm, self._registry, settings, rag),
            checkpointer=self._checkpointer,
        )

    @property
    def checkpoint_backend(self) -> str:
        return getattr(self._checkpointer, "backend_name", self._settings.checkpoint_backend)

    async def aclose(self) -> None:
        await self._client.aclose()
        if self._rag is not None:
            await self._rag.aclose()
        if self._owns_checkpointer and hasattr(self._checkpointer, "aclose"):
            await self._checkpointer.aclose()

    def thread_id(self, user_id: int, session_id: str) -> str:
        return f"{user_id}:{session_id}"

    async def delete_checkpoint(self, user_id: int, session_id: str) -> bool:
        """M6-11：删除会话时同步清理 checkpointer 状态。"""
        tid = self.thread_id(user_id, session_id)
        try:
            if hasattr(self._checkpointer, "adelete_thread"):
                await self._checkpointer.adelete_thread(tid)
                await self._checkpointer.adelete_thread(session_id)
                return True
            if hasattr(self._checkpointer, "delete_thread"):
                self._checkpointer.delete_thread(tid)
                self._checkpointer.delete_thread(session_id)
                return True
        except Exception as exc:  # noqa: BLE001
            logger.warning("delete_checkpoint_failed", thread_id=tid, error=exc.__class__.__name__)
        return False

    async def stream(
        self,
        *,
        user_id: int,
        session_id: str,
        message: str,
        trace_id: str,
        delegation_token: str,
        client_message_id: str | None = None,
    ) -> AsyncIterator[AgentEvent]:
        message_id = f"m-{uuid.uuid4().hex[:16]}"
        meta = ChatMeta(
            trace_id=trace_id,
            session_id=session_id,
            user_id=user_id,
            message_id=message_id,
        )
        yield AgentEvent(event="meta", data=meta.model_dump())

        sink = QueueEventSink()
        state = initial_state(message, user_id, session_id, trace_id)
        config = {
            "configurable": {
                "thread_id": self.thread_id(user_id, session_id),
                "sink": sink,
                "delegation_token": delegation_token,
                "trace_id": trace_id,
            },
            "recursion_limit": max(10, self._settings.graph_max_steps * 2),
        }
        async for event in self._drive_graph(state, config, sink, message_id, trace_id, session_id):
            yield event

    async def resume(
        self,
        *,
        user_id: int,
        session_id: str,
        action_id: str,
        approved: bool,
        trace_id: str,
        delegation_token: str,
        confirmed_at: str | None = None,
    ) -> AsyncIterator[AgentEvent]:
        """M6-07：恢复被 interrupt() 暂停的写操作图。"""
        message_id = f"m-{uuid.uuid4().hex[:16]}"
        meta = ChatMeta(
            trace_id=trace_id,
            session_id=session_id,
            user_id=user_id,
            message_id=message_id,
        )
        yield AgentEvent(event="meta", data=meta.model_dump())

        sink = QueueEventSink()
        config = {
            "configurable": {
                "thread_id": self.thread_id(user_id, session_id),
                "sink": sink,
                "delegation_token": delegation_token,
                "trace_id": trace_id,
            },
            "recursion_limit": max(10, self._settings.graph_max_steps * 2),
        }

        pending = await self._pending_interrupt(config)
        if pending is None or str(pending.get("actionId") or "") != action_id:
            yield AgentEvent(
                event="error",
                data={
                    "code": "ACTION_EXPIRED",
                    "message": "待确认操作已过期或不存在，请重新发起",
                    "retryable": False,
                },
            )
            return

        resume_cmd = Command(
            resume={
                "approved": approved,
                "actionId": action_id,
                "confirmedAt": confirmed_at,
            }
        )
        async for event in self._drive_graph(
            resume_cmd, config, sink, message_id, trace_id, session_id
        ):
            yield event

    async def _drive_graph(
        self,
        graph_input: Any,
        config: dict[str, Any],
        sink: QueueEventSink,
        message_id: str,
        trace_id: str,
        session_id: str,
    ) -> AsyncIterator[AgentEvent]:
        async def run_graph() -> dict[str, Any]:
            try:
                result = await self._graph.ainvoke(graph_input, config=config)
                pending = await self._pending_interrupt(config)
                if pending is not None:
                    await sink.emit("need_confirm", pending)
                    await sink.emit(
                        "done",
                        {
                            "messageId": message_id,
                            "usage": (result or {}).get("token_usage") or {"input": 0, "output": 0},
                            "finishReason": "need_confirm",
                            "traceId": trace_id,
                        },
                    )
                    return result or {}
                await sink.emit(
                    "done",
                    {
                        "messageId": message_id,
                        "usage": (result or {}).get("token_usage") or {"input": 0, "output": 0},
                        "finishReason": "stop",
                        "traceId": trace_id,
                    },
                )
                return result or {}
            except asyncio.CancelledError:
                raise
            except Exception as exc:  # noqa: BLE001
                logger.error(
                    "agent_graph_failed",
                    trace_id=trace_id,
                    session_id=session_id,
                    error=exc.__class__.__name__,
                    detail=str(exc)[:300],
                )
                await sink.emit(
                    "error",
                    {
                        "code": "AGENT_INTERNAL_ERROR",
                        "message": "助手暂时不可用，请稍后重试",
                        "retryable": True,
                    },
                )
                return {}
            finally:
                await sink.close()

        task = asyncio.create_task(run_graph())
        started = time.perf_counter()
        ttft_ms: float | None = None
        tokens_in = 0
        tokens_out = 0
        ok = True
        error_code: str | None = None
        metrics = get_metrics()
        metrics.sse_started()
        deadline = asyncio.get_running_loop().time() + self._settings.graph_max_wall_seconds
        try:
            while True:
                remaining = deadline - asyncio.get_running_loop().time()
                if remaining <= 0:
                    raise TimeoutError
                item = await asyncio.wait_for(sink.queue.get(), timeout=remaining)
                if item is None:
                    break
                event, data = item
                if event == "delta" and ttft_ms is None:
                    ttft_ms = (time.perf_counter() - started) * 1000
                if event == "tool_end":
                    metrics.record_tool(str(data.get("tool") or "unknown"), bool(data.get("ok")))
                if event == "done":
                    usage = data.get("usage") or {}
                    tokens_in = int(usage.get("input", 0))
                    tokens_out = int(usage.get("output", 0))
                    total = tokens_in + tokens_out
                    if total > self._settings.graph_max_tokens:
                        logger.warning("agent_token_budget_exceeded", total=total)
                if event == "error":
                    ok = False
                    error_code = str(data.get("code") or "AGENT_ERROR")
                yield AgentEvent(event=event, data=data)
                if event in ("done", "error"):
                    break
        except TimeoutError:
            ok = False
            error_code = "AGENT_TIMEOUT"
            task.cancel()
            with contextlib.suppress(asyncio.CancelledError):
                await task
            yield AgentEvent(
                event="error",
                data={
                    "code": "AGENT_TIMEOUT",
                    "message": "回答超时，已保留已生成内容",
                    "retryable": True,
                },
            )
        except asyncio.CancelledError:
            ok = False
            error_code = "CLIENT_CANCELLED"
            task.cancel()
            with contextlib.suppress(asyncio.CancelledError):
                await task
            raise
        finally:
            metrics.sse_finished(
                duration_ms=(time.perf_counter() - started) * 1000,
                ttft_ms=ttft_ms,
                ok=ok,
                tokens_in=tokens_in,
                tokens_out=tokens_out,
                trace_id=trace_id,
                error_code=error_code,
            )
            if not task.done():
                task.cancel()
                with contextlib.suppress(asyncio.CancelledError):
                    await task

    async def _pending_interrupt(self, config: dict[str, Any]) -> dict[str, Any] | None:
        if not hasattr(self._graph, "aget_state"):
            return None
        try:
            snapshot = await self._graph.aget_state(config)
        except Exception:  # noqa: BLE001
            return None
        if not snapshot or not getattr(snapshot, "tasks", None):
            return None
        for task in snapshot.tasks:
            interrupts = getattr(task, "interrupts", None) or ()
            if interrupts:
                value = getattr(interrupts[0], "value", None)
                if isinstance(value, dict):
                    return value
        return None


def usage_from_state(state: dict[str, Any]) -> TokenUsage:
    raw = state.get("token_usage") or {}
    return TokenUsage(input=int(raw.get("input", 0)), output=int(raw.get("output", 0)))
