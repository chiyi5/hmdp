package com.hmdp.mq.outbox;

import com.hmdp.entity.OutboxMessage;
import com.hmdp.mapper.OutboxMapper;
import com.hmdp.mq.event.EventEnvelope;
import com.hmdp.mq.metrics.MqMetrics;
import com.hmdp.mq.producer.EventSender;
import com.hmdp.mq.producer.SendOutcome;
import com.hmdp.mq.support.MqJsonCodec;
import com.hmdp.mq.support.RedisMutex;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

/**
 * outbox 定时投递（M1-06）。
 *
 * 保证：
 * - 多实例只有一个执行（Redis 锁 + 发送间隙续租，丢锁立即停止）；
 * - 发送成功才置 1，失败/未知按指数退避重试；
 * - 超过上限置 2 并打印错误日志（可接告警）；
 * - 重启后 status=0 的记录自动续投。
 *
 * 锁时长与批量的关系：默认批量 20、单条超时 3s，最坏 60s；
 * TTL 120s，并在每发送 TTL/3 后续租，避免 Broker 不可用时锁中途过期。
 */
@Slf4j
@Component
public class OutboxPublisher {

    private static final String LOCK_KEY = "lock:mq:outbox:publisher";

    @Resource
    private OutboxMapper outboxMapper;

    @Resource
    private EventSender eventSender;

    @Resource
    private MqJsonCodec codec;

    @Resource
    private RedisMutex redisMutex;

    @Resource
    private MqMetrics metrics;

    @Value("${hmdp.mq.outbox.batch-size:20}")
    private int batchSize;

    @Value("${hmdp.mq.outbox.base-retry-seconds:10}")
    private long baseRetrySeconds;

    @Value("${hmdp.mq.outbox.max-retry-seconds:600}")
    private long maxRetrySeconds;

    @Value("${hmdp.mq.outbox.max-retry-count:8}")
    private int maxRetryCount;

    @Value("${hmdp.mq.outbox.lock-ttl-seconds:120}")
    private long lockTtlSeconds;

    @Scheduled(fixedDelayString = "${hmdp.mq.outbox.poll-interval-ms:5000}",
            initialDelayString = "${hmdp.mq.outbox.initial-delay-ms:10000}")
    public void publishPending() {
        Duration ttl = Duration.ofSeconds(lockTtlSeconds);
        String token = redisMutex.tryLock(LOCK_KEY, ttl);
        if (token == null) {
            return;
        }
        try {
            List<OutboxMessage> pending = outboxMapper.findPending(batchSize);
            if (pending.isEmpty()) {
                return;
            }
            long renewAt = System.currentTimeMillis() + renewIntervalMillis();
            for (OutboxMessage message : pending) {
                publishOne(message);
                if (System.currentTimeMillis() >= renewAt) {
                    if (!redisMutex.renew(LOCK_KEY, token, ttl)) {
                        log.warn("outbox 锁已失效，停止本轮投递，避免与其他实例并发");
                        return;
                    }
                    renewAt = System.currentTimeMillis() + renewIntervalMillis();
                }
            }
            metrics.recordOutbox("BATCH");
            log.info("outbox 本轮投递 {} 条，剩余待发送 {} 条", pending.size(), outboxMapper.countPending());
        } catch (Exception e) {
            log.error("outbox 投递任务异常", e);
        } finally {
            redisMutex.unlock(LOCK_KEY, token);
        }
    }

    private long renewIntervalMillis() {
        return Math.max(lockTtlSeconds * 1000L / 3L, 1000L);
    }

    private void publishOne(OutboxMessage message) {
        try {
            EventEnvelope<Object> event = codec.parseEnvelope(message.getPayload(), Object.class);
            SendOutcome outcome = eventSender.send(message.getTopic(), message.getTag(), event.getEventId(), event);
            if (outcome.isOk()) {
                outboxMapper.markSent(message.getId());
                metrics.recordOutbox("SENT");
                return;
            }
            handleFailure(message, outcome);
        } catch (Exception e) {
            log.error("outbox 事件处理异常 id={} eventId={}", message.getId(), message.getEventId(), e);
            handleFailure(message, SendOutcome.unknown(0, e.toString()));
        }
    }

    private void handleFailure(OutboxMessage message, SendOutcome outcome) {
        int nextRetryCount = (message.getRetryCount() == null ? 0 : message.getRetryCount()) + 1;
        if (nextRetryCount >= maxRetryCount) {
            outboxMapper.scheduleRetry(message.getId(), OutboxMessage.STATUS_FAILED, null);
            metrics.recordOutbox("FAILED");
            log.error("outbox 事件超过重试上限，停止投递 id={} eventId={} retry={} lastOutcome={}",
                    message.getId(), message.getEventId(), nextRetryCount, outcome);
            return;
        }
        LocalDateTime next = nextRetry(nextRetryCount, LocalDateTime.now(), baseRetrySeconds, maxRetrySeconds);
        outboxMapper.scheduleRetry(message.getId(), OutboxMessage.STATUS_PENDING, next);
        metrics.recordOutbox("RETRY");
        log.warn("outbox 事件投递失败 id={} eventId={} retry={} next={} outcome={}",
                message.getId(), message.getEventId(), nextRetryCount, next, outcome);
    }

    /**
     * 指数退避：base * 2^(retry-1)，上限 max。
     * 抽成包可见静态方法便于单测。
     */
    static LocalDateTime nextRetry(int retryCount, LocalDateTime now, long baseSeconds, long maxSeconds) {
        int exponent = Math.min(Math.max(retryCount - 1, 0), 20);
        long delay = baseSeconds * (1L << exponent);
        if (delay < 0 || delay > maxSeconds) {
            delay = maxSeconds;
        }
        return now.plusSeconds(delay);
    }
}
