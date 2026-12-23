package com.hmdp.mq.metrics;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * MQ 指标（设计文档 M1-08）。
 *
 * 指标同时输出到 /actuator/metrics，日志中另打印关键失败事件。
 */
@Component
public class MqMetrics {

    public static final String SEND_TOTAL = "hmdp.mq.send";
    public static final String SEND_LATENCY = "hmdp.mq.send.latency";
    public static final String CONSUME_TOTAL = "hmdp.mq.consume";
    public static final String CONSUME_LATENCY = "hmdp.mq.consume.latency";
    public static final String OUTBOX_TOTAL = "hmdp.mq.outbox";
    public static final String DLQ_REPLAY_TOTAL = "hmdp.mq.dlq.replay";
    public static final String BACKLOG = "hmdp.mq.backlog";
    public static final String DLQ_MESSAGES = "hmdp.mq.dlq.messages";
    public static final String METRICS_AVAILABLE = "hmdp.mq.metrics.available";

    private final MeterRegistry registry;
    private final Map<String, AtomicLong> backlogHolders = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> dlqHolders = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> availabilityHolders = new ConcurrentHashMap<>();

    public MqMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    public void recordSend(String status, long latencyMs) {
        registry.counter(SEND_TOTAL, "status", status).increment();
        registry.timer(SEND_LATENCY).record(latencyMs, TimeUnit.MILLISECONDS);
    }

    public void recordConsume(String group, String status, long latencyMs) {
        registry.counter(CONSUME_TOTAL, "group", group, "status", status).increment();
        registry.timer(CONSUME_LATENCY, "group", group).record(latencyMs, TimeUnit.MILLISECONDS);
    }

    public void recordOutbox(String status) {
        registry.counter(OUTBOX_TOTAL, "status", status).increment();
    }

    public void recordDlqReplay(String result) {
        registry.counter(DLQ_REPLAY_TOTAL, "result", result).increment();
    }

    public void updateBacklog(String group, long value) {
        AtomicLong holder = backlogHolders.get(group);
        if (holder == null) {
            AtomicLong created = new AtomicLong();
            holder = backlogHolders.putIfAbsent(group, created);
            if (holder == null) {
                holder = created;
                Gauge.builder(BACKLOG, holder, AtomicLong::get)
                        .tags("group", group)
                        .description("RocketMQ 消费堆积量")
                        .register(registry);
            }
        }
        holder.set(value);
    }

    public void updateDlqCount(String group, long value) {
        AtomicLong holder = dlqHolders.get(group);
        if (holder == null) {
            AtomicLong created = new AtomicLong();
            holder = dlqHolders.putIfAbsent(group, created);
            if (holder == null) {
                holder = created;
                Gauge.builder(DLQ_MESSAGES, holder, AtomicLong::get)
                        .tags("group", group)
                        .description("死信队列消息数")
                        .register(registry);
            }
        }
        holder.set(value);
    }

    /**
     * 指标是否可用：1 表示最近一次采集成功，0 表示通道未建立或 Broker 不可达。
     * 健康脚本必须先看这个值，避免“指标不存在被当成 0”。
     */
    public void updateAvailability(String group, boolean available) {
        AtomicLong holder = availabilityHolders.get(group);
        if (holder == null) {
            AtomicLong created = new AtomicLong(0);
            holder = availabilityHolders.putIfAbsent(group, created);
            if (holder == null) {
                holder = created;
                Gauge.builder(METRICS_AVAILABLE, holder, AtomicLong::get)
                        .tags("group", group)
                        .description("MQ 指标采集是否可用（1/0）")
                        .register(registry);
            }
        }
        holder.set(available ? 1L : 0L);
    }
}
