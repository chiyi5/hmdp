package com.hmdp.mq.consumer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmdp.mq.event.EventEnvelope;
import com.hmdp.mq.event.EventType;
import com.hmdp.mq.idempotent.MessageConsumeLogService;
import com.hmdp.mq.metrics.MqMetrics;
import com.hmdp.mq.support.MqJsonCodec;
import org.apache.rocketmq.common.message.MessageExt;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AbstractEventConsumerTest {

    @Mock
    private MqJsonCodec codec;

    @Mock
    private MessageConsumeLogService consumeLogService;

    @Mock
    private TransactionTemplate transactionTemplate;

    @Mock
    private MqMetrics metrics;

    private TestConsumer consumer;

    @BeforeEach
    void setUp() {
        consumer = new TestConsumer();
        ReflectionTestUtils.setField(consumer, "codec", codec);
        ReflectionTestUtils.setField(consumer, "consumeLogService", consumeLogService);
        ReflectionTestUtils.setField(consumer, "transactionTemplate", transactionTemplate);
        ReflectionTestUtils.setField(consumer, "metrics", metrics);

        lenient().when(transactionTemplate.execute(any())).thenAnswer(invocation -> {
            TransactionCallback<?> callback = invocation.getArgument(0);
            return callback.doInTransaction(mock(TransactionStatus.class));
        });
    }

    @Test
    void duplicateEventIsNotHandled() {
        EventEnvelope<Map<String, Object>> event = event();
        when(codec.parseEnvelope(anyString(), any(Class.class))).thenReturn(event);
        when(consumeLogService.tryInsert(event.getEventId(), "test-group")).thenReturn(false);

        consumer.onMessage(message(event));

        assertEquals(0, consumer.handled);
        verify(metrics).recordConsume(eq("test-group"), eq("DUPLICATE"), anyLong());
    }

    @Test
    void firstDeliveryIsHandledOnce() {
        EventEnvelope<Map<String, Object>> event = event();
        when(codec.parseEnvelope(anyString(), any(Class.class))).thenReturn(event);
        when(consumeLogService.tryInsert(event.getEventId(), "test-group")).thenReturn(true);

        consumer.onMessage(message(event));

        assertEquals(1, consumer.handled);
        verify(metrics).recordConsume(eq("test-group"), eq("SUCCESS"), anyLong());
    }

    @Test
    void businessFailureMarksFailedAndRethrows() {
        EventEnvelope<Map<String, Object>> event = event();
        when(codec.parseEnvelope(anyString(), any(Class.class))).thenReturn(event);
        when(consumeLogService.tryInsert(event.getEventId(), "test-group")).thenReturn(true);
        consumer.fail = true;

        assertThrows(IllegalStateException.class, () -> consumer.onMessage(message(event)));
        verify(metrics).recordConsume(eq("test-group"), eq("FAILED"), anyLong());
        verify(consumeLogService, never()).exists(anyString(), anyString());
    }

    private EventEnvelope<Map<String, Object>> event() {
        Map<String, Object> payload = new HashMap<>();
        payload.put("behavior", "VIEW");
        return EventEnvelope.of(EventType.USER_BEHAVIOR, "test", 1L, payload, "trace-1");
    }

    private MessageExt message(EventEnvelope<Map<String, Object>> event) {
        MessageExt message = new MessageExt();
        message.setBody(new MqJsonCodec(new ObjectMapper()).toJson(event).getBytes(StandardCharsets.UTF_8));
        message.setMsgId("msg-1");
        message.setTopic("hmdp-user-behavior");
        message.setTags("VIEW");
        message.setReconsumeTimes(0);
        return message;
    }

    @SuppressWarnings("unchecked")
    static class TestConsumer extends AbstractEventConsumer<Map<String, Object>> {

        int handled;
        boolean fail;

        TestConsumer() {
            super((Class<Map<String, Object>>) (Class<?>) Map.class, "test-group");
        }

        @Override
        protected void handle(EventEnvelope<Map<String, Object>> event, ConsumeContext context) {
            if (fail) {
                throw new IllegalStateException("boom");
            }
            handled++;
        }
    }
}
