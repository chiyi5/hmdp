package com.hmdp.agent;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

/**
 * Agent / 工具 / RAG 可观测指标（M7-08）。
 *
 * 命名遵循 Micrometer 规范，通过 /actuator/metrics 暴露，便于后续无侵入对接 Prometheus + Grafana。
 */
@Component
public class AgentMetrics {

    private final MeterRegistry registry;
    private final Timer chatDurationTimer;
    private final Timer resumeDurationTimer;
    private final Timer toolDurationTimer;

    public AgentMetrics(MeterRegistry registry) {
        this.registry = registry;
        this.chatDurationTimer = Timer.builder("hmdp.agent.chat.duration")
                .tag("endpoint", "chat")
                .publishPercentiles(0.5, 0.95, 0.99)
                .register(registry);
        this.resumeDurationTimer = Timer.builder("hmdp.agent.chat.duration")
                .tag("endpoint", "resume")
                .publishPercentiles(0.5, 0.95, 0.99)
                .register(registry);
        this.toolDurationTimer = Timer.builder("hmdp.agent.tool.duration")
                .publishPercentiles(0.5, 0.95, 0.99)
                .register(registry);
    }

    public void recordChatRequest(String endpoint, String outcome) {
        registry.counter("hmdp.agent.chat.requests", "endpoint", endpoint, "outcome", outcome).increment();
    }

    public void recordChatDuration(String endpoint, long durationMs) {
        Timer target = "resume".equals(endpoint) ? resumeDurationTimer : chatDurationTimer;
        target.record(Math.max(0L, durationMs), TimeUnit.MILLISECONDS);
    }

    public void recordConfirmStage(String stage) {
        registry.counter("hmdp.agent.confirm", "stage", stage).increment();
    }

    public void recordTokens(long inputTokens, long outputTokens) {
        if (inputTokens > 0) {
            registry.counter("hmdp.agent.tokens", "direction", "input").increment(inputTokens);
        }
        if (outputTokens > 0) {
            registry.counter("hmdp.agent.tokens", "direction", "output").increment(outputTokens);
        }
    }

    public void recordToolCall(String tool, boolean ok, String code, long latencyMs) {
        registry.counter("hmdp.agent.tool.calls",
                "tool", tool == null ? "unknown" : tool,
                "ok", String.valueOf(ok),
                "code", code == null ? "UNKNOWN" : code).increment();
        toolDurationTimer.record(Math.max(0L, latencyMs), TimeUnit.MILLISECONDS);
    }

    public void recordRagSync(String op, String result) {
        registry.counter("hmdp.rag.sync",
                "op", op == null ? "unknown" : op,
                "result", result == null ? "unknown" : result).increment();
    }

    public void recordHttpRequest(int status) {
        String family = (status / 100) + "xx";
        registry.counter("hmdp.http.requests", "status_family", family).increment();
    }
}
