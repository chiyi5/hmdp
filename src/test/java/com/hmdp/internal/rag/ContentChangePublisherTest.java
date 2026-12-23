package com.hmdp.internal.rag;

import com.hmdp.mq.constant.MqConstants;
import com.hmdp.mq.event.EventEnvelope;
import com.hmdp.mq.event.payload.ContentChangedEvent;
import com.hmdp.mq.producer.MessageProducer;
import com.hmdp.mq.producer.SendOutcome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ContentChangePublisherTest {

    @Mock
    private MessageProducer messageProducer;

    @InjectMocks
    private ContentChangePublisher publisher;

    @Test
    void shopChangePublishesUpsertEvent() {
        when(messageProducer.sendAsync(anyString(), anyString(), anyString(), any()))
                .thenReturn(CompletableFuture.completedFuture(SendOutcome.ok("msg-1", 1)));

        publisher.shopChanged(12L);

        ArgumentCaptor<EventEnvelope> captor = ArgumentCaptor.forClass(EventEnvelope.class);
        verify(messageProducer).sendAsync(
                eq(MqConstants.Topics.CONTENT_CHANGE),
                eq(MqConstants.Tags.SHOP_CHANGED),
                eq("shop:12"),
                captor.capture());
        ContentChangedEvent payload = (ContentChangedEvent) captor.getValue().getPayload();
        assertEquals("shop", payload.getDocType());
        assertEquals(12L, payload.getSourceId());
        assertEquals("UPSERT", payload.getOp());
        assertEquals("CONTENT_CHANGED", captor.getValue().getEventType());
    }

    @Test
    void deleteOpIsNormalized() {
        when(messageProducer.sendAsync(anyString(), anyString(), anyString(), any()))
                .thenReturn(CompletableFuture.completedFuture(SendOutcome.ok("msg-2", 1)));

        publisher.publish("comment", 12L, "delete");

        ArgumentCaptor<EventEnvelope> captor = ArgumentCaptor.forClass(EventEnvelope.class);
        verify(messageProducer).sendAsync(
                eq(MqConstants.Topics.CONTENT_CHANGE),
                eq(MqConstants.Tags.COMMENT_CHANGED),
                eq("comment:12"),
                captor.capture());
        assertEquals("DELETE", ((ContentChangedEvent) captor.getValue().getPayload()).getOp());
    }
}
