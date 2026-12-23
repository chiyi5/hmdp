package com.hmdp.seckill;

/** 对账差异类型。 */
public enum ReconcileDiffType {
    OK,
    MISSING,
    REDIS_LOW,
    REDIS_HIGH,
    OVER_SOLD,
    MYSQL_MISMATCH
}
