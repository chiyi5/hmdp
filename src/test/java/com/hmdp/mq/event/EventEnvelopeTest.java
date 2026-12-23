package com.hmdp.mq.event;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmdp.mq.support.MqJsonCodec;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class EventEnvelopeTest {

    private final MqJsonCodec codec = new MqJsonCodec(new ObjectMapper());

    @Test
    void roundTripsWithPayload() {
        Map<String, Object> payload = new HashMap<>();
        payload.put("voucherId", 2001);
        payload.put("requestId", "r-1");

        EventEnvelope<Map<String, Object>> envelope =
                EventEnvelope.of(EventType.SECKILL_ORDER_REQUESTED, "hmdp-order-service", 1024L, payload, "trace-1");

        String json = codec.toJson(envelope);
        EventEnvelope<Map<String, Object>> parsed =
                codec.parseEnvelope(json, (Class<Map<String, Object>>) (Class<?>) Map.class);

        assertEquals(envelope.getEventId(), parsed.getEventId());
        assertEquals("SECKILL_ORDER_REQUESTED", parsed.getEventType());
        assertEquals(1, parsed.getVersion());
        assertEquals("trace-1", parsed.getTraceId());
        assertEquals(1024L, parsed.getUserId());
        assertEquals(2001, ((Number) parsed.getPayload().get("voucherId")).intValue());
    }

    @Test
    void ignoresUnknownFieldsForForwardCompatibility() {
        String json = "{\"eventId\":\"01JCM8Z3K4T9R2V6Q1N7X5B0AD\","
                + "\"eventType\":\"USER_BEHAVIOR\",\"version\":1,"
                + "\"occurredAt\":\"2026-11-04T15:30:00+08:00\","
                + "\"traceId\":\"t-1\",\"producer\":\"p\",\"userId\":1,"
                + "\"newFieldFromFuture\":\"ignored\",\"payload\":{\"behavior\":\"VIEW\"}}";

        EventEnvelope<Map<String, Object>> parsed =
                codec.parseEnvelope(json, (Class<Map<String, Object>>) (Class<?>) Map.class);

        assertEquals("USER_BEHAVIOR", parsed.getEventType());
        assertEquals("VIEW", parsed.getPayload().get("behavior"));
        assertNull(parsed.getPayload().get("newFieldFromFuture"));
    }

    @Test
    void rejectsUnknownEventType() {
        assertThrows(IllegalArgumentException.class, () -> EventType.fromCode("NOT_EXISTS"));
    }
}
