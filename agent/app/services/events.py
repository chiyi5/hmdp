"""SSE 事件汇：图节点通过 config.configurable.sink 推送事件。"""

from __future__ import annotations

import asyncio
from typing import Any, Protocol


class EventSink(Protocol):
    async def emit(self, event: str, data: dict[str, Any]) -> None: ...


class QueueEventSink:
    def __init__(self) -> None:
        self.queue: asyncio.Queue[tuple[str, dict[str, Any]] | None] = asyncio.Queue()

    async def emit(self, event: str, data: dict[str, Any]) -> None:
        await self.queue.put((event, data))

    async def close(self) -> None:
        await self.queue.put(None)
