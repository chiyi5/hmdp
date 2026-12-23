package com.hmdp.config;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TraceIdFilterTest {

    @Test
    void keepsSafeIncomingTraceId() {
        assertEquals("abcDEF123-_.x", TraceIdFilter.resolveTraceId("abcDEF123-_.x"));
        assertEquals("trace-0001", TraceIdFilter.resolveTraceId("  trace-0001  "));
    }

    @Test
    void regeneratesMissingOrIllegalTraceId() {
        String generated = TraceIdFilter.resolveTraceId(null);
        assertEquals(32, generated.length());
        assertTrue(generated.matches("[0-9a-f]{32}"));

        assertNotEquals("bad\r\nvalue", TraceIdFilter.resolveTraceId("bad\r\nvalue"));
        assertEquals(32, TraceIdFilter.resolveTraceId("short").length());
        assertEquals(32, TraceIdFilter.resolveTraceId("x".repeat(65)).length());
    }
}
