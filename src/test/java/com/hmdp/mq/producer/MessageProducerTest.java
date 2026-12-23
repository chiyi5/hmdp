package com.hmdp.mq.producer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmdp.mq.event.EventEnvelope;
import com.hmdp.mq.event.EventType;
import com.hmdp.mq.metrics.MqMetrics;
import com.hmdp.mq.support.MqJsonCodec;
import org.apache.rocketmq.client.exception.MQBrokerException;
import org.apache.rocketmq.remoting.exception.RemotingConnectException;
import org.apache.rocketmq.remoting.exception.RemotingTimeoutException;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessagingException;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class MessageProducerTest {

    @Mock
    private RocketMQTemplate rocketMQTemplate;

    @Mock
    private MqMetrics metrics;

    private MessageProducer producer;

    @BeforeEach
    void setUp() {
        producer = new MessageProducer();
        ReflectionTestUtils.setField(producer, "rocketMQTemplate", rocketMQTemplate);
        ReflectionTestUtils.setField(producer, "codec", new MqJsonCodec(new ObjectMapper()));
        ReflectionTestUtils.setField(producer, "metrics", metrics);
    }

    @Test
    void mapsSendOk() {
        SendResult result = new SendResult();
        result.setSendStatus(SendStatus.SEND_OK);
        result.setMsgId("msg-1");
        when(rocketMQTemplate.syncSend(anyString(), any(Message.class), anyLong())).thenReturn(result);

        SendOutcome outcome = producer.send("hmdp-user-behavior", "VIEW", "user:1", envelope());

        assertEquals(SendOutcome.Status.SEND_OK, outcome.getStatus());
        assertEquals("msg-1", outcome.getMessageId());
        verify(metrics).recordSend(eq("SEND_OK"), anyLong());
    }

    @Test
    void brokerRejectionIsFailed() {
        when(rocketMQTemplate.syncSend(anyString(), any(Message.class), anyLong()))
                .thenThrow(new MessagingException("send failed", new MQBrokerException(1, "rejected")));

        SendOutcome outcome = producer.send("hmdp-user-behavior", "VIEW", "user:1", envelope());

        assertEquals(SendOutcome.Status.SEND_FAILED, outcome.getStatus());
        verify(metrics).recordSend(eq("SEND_FAILED"), anyLong());
    }

    @Test
    void timeoutIsUnknown() {
        when(rocketMQTemplate.syncSend(anyString(), any(Message.class), anyLong()))
                .thenThrow(new MessagingException("timeout", new RemotingTimeoutException("127.0.0.1")));

        SendOutcome outcome = producer.send("hmdp-user-behavior", "VIEW", "user:1", envelope());

        assertEquals(SendOutcome.Status.SEND_UNKNOWN, outcome.getStatus());
        verify(metrics).recordSend(eq("SEND_UNKNOWN"), anyLong());
    }

    @Test
    void connectRefusedIsDefiniteFailedForImmediateCompensation() {
        when(rocketMQTemplate.syncSend(anyString(), any(Message.class), anyLong()))
                .thenThrow(new MessagingException("connect failed", new RemotingConnectException("127.0.0.1:10911")));

        SendOutcome outcome = producer.send("hmdp-seckill-order", "CREATE", "1:10", envelope());

        assertEquals(SendOutcome.Status.SEND_FAILED, outcome.getStatus());
        verify(metrics).recordSend(eq("SEND_FAILED"), anyLong());
    }

    @Test
    void delaySendUsesDelayLevel() {
        SendResult result = new SendResult();
        result.setSendStatus(SendStatus.SEND_OK);
        result.setMsgId("msg-2");
        when(rocketMQTemplate.syncSend(anyString(), any(Message.class), anyLong(), eq(3))).thenReturn(result);

        SendOutcome outcome = producer.sendDelay("hmdp-order-timeout", "CHECK", "order:1", envelope(), 3);

        assertEquals(SendOutcome.Status.SEND_OK, outcome.getStatus());
    }

    private EventEnvelope<Map<String, Object>> envelope() {
        Map<String, Object> payload = new HashMap<>();
        payload.put("shopId", 1);
        return EventEnvelope.of(EventType.USER_BEHAVIOR, "test", 1L, payload, "trace-1");
    }
}
