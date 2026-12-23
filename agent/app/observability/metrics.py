"""Agent / RAG / HTTP 轻量可观测指标采集与导出（M7-08）。

无需额外依赖即可暴露：
- GET /metrics（默认 JSON 看板，便于脚本与前端运维页消费）
- GET /metrics?format=prometheus（Prometheus 文本格式，便于后续直连 Grafana）
"""

from __future__ import annotations

import threading
import time
from collections import Counter, deque
from typing import Any


class _LatencyWindow:
    """固定窗口耗时统计，支持 O(n log n) 精确分位（n <= 512）。"""

    def __init__(self, maxlen: int = 512) -> None:
        self._samples: deque[float] = deque(maxlen=maxlen)
        self._count = 0
        self._total = 0.0

    def record(self, ms: float) -> None:
        value = max(0.0, float(ms))
        self._samples.append(value)
        self._count += 1
        self._total += value

    def summary(self) -> dict[str, Any]:
        if not self._samples:
            return {"count": self._count, "avgMs": 0.0, "p50Ms": 0.0, "p95Ms": 0.0, "p99Ms": 0.0}
        ordered = sorted(self._samples)
        n = len(ordered)

        def pct(p: float) -> float:
            idx = min(n - 1, max(0, int((n - 1) * p + 0.9999)))
            return round(ordered[idx], 2)

        return {
            "count": self._count,
            "avgMs": round(self._total / max(1, self._count), 2),
            "p50Ms": pct(0.50),
            "p95Ms": pct(0.95),
            "p99Ms": pct(0.99),
        }


class AgentMetricsCollector:
    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._started_at = time.time()
        self._http_total: Counter[str] = Counter()
        self._http_latency = _LatencyWindow()
        self._sse_active = 0
        self._sse_completed = 0
        self._sse_errors = 0
        self._sse_ttft = _LatencyWindow()
        self._sse_duration = _LatencyWindow()
        self._tokens_in = 0
        self._tokens_out = 0
        self._rag_modes: Counter[str] = Counter()
        self._rag_latency = _LatencyWindow()
        self._rag_qdrant_failures = 0
        self._tool_calls: Counter[tuple[str, bool]] = Counter()
        self._recent_errors: deque[dict[str, Any]] = deque(maxlen=50)

    def record_http(
        self, method: str, path: str, status: int, duration_ms: float, trace_id: str = ""
    ) -> None:
        family = f"{status // 100}xx"
        with self._lock:
            self._http_total[family] += 1
            self._http_latency.record(duration_ms)
            if status >= 500:
                self._recent_errors.append(
                    {
                        "ts": int(time.time()),
                        "traceId": trace_id,
                        "kind": "http",
                        "detail": f"{method} {path} -> {status}",
                    }
                )

    def sse_started(self) -> None:
        with self._lock:
            self._sse_active += 1

    def sse_finished(
        self,
        *,
        duration_ms: float,
        ttft_ms: float | None = None,
        ok: bool = True,
        tokens_in: int = 0,
        tokens_out: int = 0,
        trace_id: str = "",
        error_code: str | None = None,
    ) -> None:
        with self._lock:
            self._sse_active = max(0, self._sse_active - 1)
            self._sse_duration.record(duration_ms)
            if ttft_ms is not None:
                self._sse_ttft.record(ttft_ms)
            if ok:
                self._sse_completed += 1
            else:
                self._sse_errors += 1
                self._recent_errors.append(
                    {
                        "ts": int(time.time()),
                        "traceId": trace_id,
                        "kind": "sse",
                        "detail": error_code or "SSE_ERROR",
                    }
                )
            self._tokens_in += max(0, int(tokens_in))
            self._tokens_out += max(0, int(tokens_out))

    def record_rag(
        self, mode: str, duration_ms: float, *, qdrant_failed: bool = False, trace_id: str = ""
    ) -> None:
        with self._lock:
            self._rag_modes[mode] += 1
            self._rag_latency.record(duration_ms)
            if qdrant_failed:
                self._rag_qdrant_failures += 1
                self._recent_errors.append(
                    {
                        "ts": int(time.time()),
                        "traceId": trace_id,
                        "kind": "rag",
                        "detail": f"qdrant_fallback:{mode}",
                    }
                )

    def record_tool(self, tool: str, ok: bool) -> None:
        with self._lock:
            self._tool_calls[(tool, bool(ok))] += 1

    def snapshot(self) -> dict[str, Any]:
        with self._lock:
            http_total = sum(self._http_total.values())
            http_5xx = self._http_total.get("5xx", 0)
            rag_total = sum(self._rag_modes.values())
            rag_fail_rate = (self._rag_qdrant_failures / rag_total) if rag_total else 0.0
            tool_total = sum(self._tool_calls.values())
            tool_ok = sum(v for (_, ok), v in self._tool_calls.items() if ok)
            return {
                "uptimeSeconds": int(time.time() - self._started_at),
                "http": {
                    "total": http_total,
                    "byFamily": dict(self._http_total),
                    "error5xxRate": round(http_5xx / http_total, 4) if http_total else 0.0,
                    "latency": self._http_latency.summary(),
                },
                "sse": {
                    "active": self._sse_active,
                    "completed": self._sse_completed,
                    "errors": self._sse_errors,
                    "ttft": self._sse_ttft.summary(),
                    "duration": self._sse_duration.summary(),
                },
                "tokens": {
                    "input": self._tokens_in,
                    "output": self._tokens_out,
                    "total": self._tokens_in + self._tokens_out,
                },
                "rag": {
                    "total": rag_total,
                    "byMode": dict(self._rag_modes),
                    "qdrantFailures": self._rag_qdrant_failures,
                    "qdrantFailureRate": round(rag_fail_rate, 4),
                    "latency": self._rag_latency.summary(),
                },
                "tools": {
                    "total": tool_total,
                    "successRate": round(tool_ok / tool_total, 4) if tool_total else 1.0,
                },
                "recentErrors": list(self._recent_errors)[-10:],
            }

    def to_prometheus(self) -> str:
        snap = self.snapshot()
        lines = [
            "# TYPE hmdp_agent_http_requests_total counter",
            f'hmdp_agent_http_requests_total{{family="all"}} {snap["http"]["total"]}',
            f'hmdp_agent_http_requests_total{{family="5xx"}} {snap["http"]["byFamily"].get("5xx", 0)}',
            "# TYPE hmdp_agent_sse_active gauge",
            f'hmdp_agent_sse_active {snap["sse"]["active"]}',
            "# TYPE hmdp_agent_sse_ttft_p95_ms gauge",
            f'hmdp_agent_sse_ttft_p95_ms {snap["sse"]["ttft"]["p95Ms"]}',
            "# TYPE hmdp_agent_rag_latency_p95_ms gauge",
            f'hmdp_agent_rag_latency_p95_ms {snap["rag"]["latency"]["p95Ms"]}',
            "# TYPE hmdp_agent_rag_qdrant_failure_rate gauge",
            f'hmdp_agent_rag_qdrant_failure_rate {snap["rag"]["qdrantFailureRate"]}',
            "# TYPE hmdp_agent_tokens_total counter",
            f'hmdp_agent_tokens_total{{direction="input"}} {snap["tokens"]["input"]}',
            f'hmdp_agent_tokens_total{{direction="output"}} {snap["tokens"]["output"]}',
        ]
        return "\n".join(lines) + "\n"


_GLOBAL_METRICS = AgentMetricsCollector()


def get_metrics() -> AgentMetricsCollector:
    return _GLOBAL_METRICS


def reset_metrics() -> None:
    global _GLOBAL_METRICS
    _GLOBAL_METRICS = AgentMetricsCollector()
