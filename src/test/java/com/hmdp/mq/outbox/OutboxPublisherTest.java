package com.hmdp.mq.outbox;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;

class OutboxPublisherTest {

    private final LocalDateTime now = LocalDateTime.of(2026, 11, 23, 12, 0, 0);

    @Test
    void backsOffExponentially() {
        assertEquals(now.plusSeconds(10), OutboxPublisher.nextRetry(1, now, 10, 600));
        assertEquals(now.plusSeconds(20), OutboxPublisher.nextRetry(2, now, 10, 600));
        assertEquals(now.plusSeconds(40), OutboxPublisher.nextRetry(3, now, 10, 600));
        assertEquals(now.plusSeconds(80), OutboxPublisher.nextRetry(4, now, 10, 600));
    }

    @Test
    void capsAtMaxDelay() {
        assertEquals(now.plusSeconds(600), OutboxPublisher.nextRetry(10, now, 10, 600));
        assertEquals(now.plusSeconds(600), OutboxPublisher.nextRetry(100, now, 10, 600));
    }

    @Test
    void firstRetryUsesBaseDelay() {
        assertEquals(now.plusSeconds(5), OutboxPublisher.nextRetry(1, now, 5, 300));
    }
}
