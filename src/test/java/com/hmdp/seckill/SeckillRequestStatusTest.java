package com.hmdp.seckill;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SeckillRequestStatusTest {

    @Test
    void mapsDbCodes() {
        assertEquals(0, SeckillRequestStatus.QUEUED.dbCode());
        assertEquals(1, SeckillRequestStatus.CREATED.dbCode());
        assertEquals(2, SeckillRequestStatus.FAILED.dbCode());
        assertEquals(3, SeckillRequestStatus.CANCELLED.dbCode());
        assertEquals(4, SeckillRequestStatus.SENDING_UNKNOWN.dbCode());
        assertEquals(SeckillRequestStatus.SENDING_UNKNOWN, SeckillRequestStatus.fromDb(4));
        assertEquals(SeckillRequestStatus.FAILED, SeckillRequestStatus.fromDb(99));
    }

    @Test
    void allowsExpectedTransitions() {
        assertTrue(SeckillRequestStatus.QUEUED.canTransitionTo(SeckillRequestStatus.SENDING_UNKNOWN));
        assertTrue(SeckillRequestStatus.QUEUED.canTransitionTo(SeckillRequestStatus.CREATED));
        assertTrue(SeckillRequestStatus.SENDING_UNKNOWN.canTransitionTo(SeckillRequestStatus.CREATED));
        assertTrue(SeckillRequestStatus.SENDING_UNKNOWN.canTransitionTo(SeckillRequestStatus.FAILED));
        assertTrue(SeckillRequestStatus.CREATED.canTransitionTo(SeckillRequestStatus.CANCELLED));
    }

    @Test
    void rejectsIllegalTransitions() {
        assertFalse(SeckillRequestStatus.CREATED.canTransitionTo(SeckillRequestStatus.FAILED));
        assertFalse(SeckillRequestStatus.FAILED.canTransitionTo(SeckillRequestStatus.CREATED));
        assertFalse(SeckillRequestStatus.CANCELLED.canTransitionTo(SeckillRequestStatus.CREATED));
        assertFalse(SeckillRequestStatus.SENDING_UNKNOWN.canTransitionTo(SeckillRequestStatus.QUEUED));
    }
}
