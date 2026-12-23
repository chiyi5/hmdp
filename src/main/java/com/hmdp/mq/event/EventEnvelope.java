package com.hmdp.mq.event;

import com.hmdp.mq.support.TraceContext;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.OffsetDateTime;

/**
 * 统一消息信封（设计文档 3.1）。
 * 业务字段放 payload；消费方必须忽略未知字段并校验 version。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class EventEnvelope<T> {

    public static final int CURRENT_VERSION = 1;

    private String eventId;
    private String eventType;
    private int version;
    private String occurredAt;
    private String traceId;
    private String producer;
    private Long userId;
    private T payload;

    public static <T> EventEnvelope<T> of(EventType type, String producer, Long userId, T payload) {
        return of(type, producer, userId, payload, TraceContext.currentTraceId());
    }

    public static <T> EventEnvelope<T> of(EventType type, String producer, Long userId,
                                          T payload, String traceId) {
        EventEnvelope<T> envelope = new EventEnvelope<>();
        envelope.setEventId(Ulid.next());
        envelope.setEventType(type.code());
        envelope.setVersion(CURRENT_VERSION);
        envelope.setOccurredAt(OffsetDateTime.now().toString());
        envelope.setTraceId(traceId);
        envelope.setProducer(producer);
        envelope.setUserId(userId);
        envelope.setPayload(payload);
        return envelope;
    }
}
