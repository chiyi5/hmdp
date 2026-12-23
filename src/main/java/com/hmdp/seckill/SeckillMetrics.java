package com.hmdp.seckill;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

/** 秒杀链路指标（M2 + M7-08 延迟分位补齐）。 */
@Component
public class SeckillMetrics {

    private final MeterRegistry registry;
    private final Timer acceptTimer;
    private final Timer consumeTimer;

    public SeckillMetrics(MeterRegistry registry) {
        this.registry = registry;
        this.acceptTimer = Timer.builder("hmdp.seckill.accept.duration")
                .publishPercentiles(0.5, 0.95, 0.99)
                .register(registry);
        this.consumeTimer = Timer.builder("hmdp.seckill.consume.duration")
                .publishPercentiles(0.5, 0.95, 0.99)
                .register(registry);
    }

    public void recordAccept(String result) {
        registry.counter("hmdp.seckill.accept", "result", result).increment();
    }

    public void recordAcceptDuration(long duration, TimeUnit unit) {
        acceptTimer.record(Math.max(0L, duration), unit);
    }

    public void recordOrder(String result) {
        registry.counter("hmdp.seckill.order", "result", result).increment();
    }

    public void recordConsumeDuration(long duration, TimeUnit unit) {
        consumeTimer.record(Math.max(0L, duration), unit);
    }

    public void recordCancel(String result) {
        registry.counter("hmdp.seckill.cancel", "result", result).increment();
    }

    public void recordReconcile(String type, String action) {
        registry.counter("hmdp.seckill.reconcile", "type", type, "action", action).increment();
    }
}
