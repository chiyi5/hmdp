package com.hmdp.seckill;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SeckillReconcileServiceTest {

    @Test
    void detectsOk() {
        assertEquals(ReconcileDiffType.OK,
                SeckillReconcileService.classify(40, 40, 100, 60));
    }

    @Test
    void detectsRedisLow() {
        assertEquals(ReconcileDiffType.REDIS_LOW,
                SeckillReconcileService.classify(39, 40, 100, 60));
    }

    @Test
    void detectsRedisHigh() {
        assertEquals(ReconcileDiffType.REDIS_HIGH,
                SeckillReconcileService.classify(41, 40, 100, 60));
    }

    @Test
    void detectsOversold() {
        assertEquals(ReconcileDiffType.OVER_SOLD,
                SeckillReconcileService.classify(0, -5, 100, 101));
    }

    @Test
    void detectsMysqlMismatch() {
        assertEquals(ReconcileDiffType.MYSQL_MISMATCH,
                SeckillReconcileService.classify(40, 40, 100, 50));
    }
}
