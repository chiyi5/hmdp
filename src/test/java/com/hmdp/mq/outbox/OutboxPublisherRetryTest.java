package com.hmdp.mq.outbox;

import com.hmdp.entity.OutboxMessage;
import com.hmdp.mapper.OutboxMapper;
import com.hmdp.mq.event.EventEnvelope;
import com.hmdp.mq.metrics.MqMetrics;
import com.hmdp.mq.producer.EventSender;
import com.hmdp.mq.producer.SendOutcome;
import com.hmdp.mq.support.MqJsonCodec;
import com.hmdp.mq.support.RedisMutex;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * outbox 重试状态机（M1-06）。
 * 不启动 Broker，用 EventSender 桩模拟“失败 N 次后成功”，验证失败退避、成功置 1、超限置 2。
 * 真实断 Broker 的场景由 M7 故障注入覆盖（F 系列）。
 */
@ExtendWith(MockitoExtension.class)
class OutboxPublisherRetryTest {

    @Mock
    private OutboxMapper outboxMapper;

    @Mock
    private MqJsonCodec codec;

    @Mock
    private RedisMutex redisMutex;

    @Mock
    private MqMetrics metrics;

    private StubSender sender;
    private OutboxPublisher publisher;

    @BeforeEach
    void setUp() {
        sender = new StubSender();
        publisher = new OutboxPublisher();
        ReflectionTestUtils.setField(publisher, "outboxMapper", outboxMapper);
        ReflectionTestUtils.setField(publisher, "eventSender", sender);
        ReflectionTestUtils.setField(publisher, "codec", codec);
        ReflectionTestUtils.setField(publisher, "redisMutex", redisMutex);
        ReflectionTestUtils.setField(publisher, "metrics", metrics);
        ReflectionTestUtils.setField(publisher, "batchSize", 20);
        ReflectionTestUtils.setField(publisher, "baseRetrySeconds", 10L);
        ReflectionTestUtils.setField(publisher, "maxRetrySeconds", 600L);
        ReflectionTestUtils.setField(publisher, "maxRetryCount", 3);
        ReflectionTestUtils.setField(publisher, "lockTtlSeconds", 120L);

        lenient().when(redisMutex.tryLock(anyString(), any(Duration.class))).thenReturn("token");
        lenientCodec();
    }

    @Test
    void failedSendIsScheduledForRetry() {
        when(outboxMapper.findPending(anyInt())).thenReturn(Collections.singletonList(row(0)));
        sender.failNext(SendOutcome.unknown(5, "broker down"), SendOutcome.unknown(5, "broker down"));

        publisher.publishPending();

        verify(outboxMapper).scheduleRetry(eq(1L), eq(OutboxMessage.STATUS_PENDING), any(LocalDateTime.class));
        verify(outboxMapper, never()).markSent(any());
    }

    @Test
    void successfulRetryMarksSent() {
        when(outboxMapper.findPending(anyInt())).thenReturn(Collections.singletonList(row(1)));
        sender.succeedNext();

        publisher.publishPending();

        verify(outboxMapper).markSent(1L);
    }

    @Test
    void retryLimitMarksFailed() {
        when(outboxMapper.findPending(anyInt())).thenReturn(Collections.singletonList(row(2)));
        sender.failNext(SendOutcome.failed(5, "rejected"));

        publisher.publishPending();

        verify(outboxMapper).scheduleRetry(eq(1L), eq(OutboxMessage.STATUS_FAILED), eq(null));
    }

    @Test
    void doesNothingWhenLockNotAcquired() {
        when(redisMutex.tryLock(anyString(), any(Duration.class))).thenReturn(null);

        publisher.publishPending();

        verify(outboxMapper, never()).findPending(anyInt());
    }

    @SuppressWarnings("unchecked")
    private void lenientCodec() {
        EventEnvelope<Map<String, Object>> event =
                EventEnvelope.of(com.hmdp.mq.event.EventType.USER_BEHAVIOR, "test", 1L,
                        new ConcurrentHashMap<>(), "trace-1");
        lenient().doReturn(event).when(codec).parseEnvelope(anyString(), any(Class.class));    }

    private OutboxMessage row(int retryCount) {
        OutboxMessage message = new OutboxMessage();
        message.setId(1L);
        message.setEventId("event-1");
        message.setTopic("hmdp-user-behavior");
        message.setTag("VIEW");
        message.setPayload("{}");
        message.setStatus(OutboxMessage.STATUS_PENDING);
        message.setRetryCount(retryCount);
        return message;
    }

    static class StubSender implements EventSender {

        private final Deque<SendOutcome> outcomes = new ArrayDeque<>();

        void failNext(SendOutcome... results) {
            Collections.addAll(outcomes, results);
        }

        void succeedNext() {
            outcomes.add(SendOutcome.ok("msg-1", 1));
        }

        @Override
        public SendOutcome send(String topic, String tag, String key, EventEnvelope<?> event) {
            return outcomes.isEmpty() ? SendOutcome.ok("msg-default", 1) : outcomes.poll();
        }
    }
}
