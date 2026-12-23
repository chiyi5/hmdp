package com.hmdp.seckill;

/**
 * 秒杀请求状态机。
 *
 * 内部状态与 DB 映射：
 *   QUEUED(0) -> SENDING_UNKNOWN(4) -> CREATED(1) / FAILED(2) / CANCELLED(3)
 *   QUEUED(0) -> CREATED(1) / FAILED(2)
 *   CREATED(1) -> CANCELLED(3)（超时未支付）
 *
 * SENDING_UNKNOWN 单独占一个 DB 状态，便于 10 秒核查任务按状态扫描。
 */
public enum SeckillRequestStatus {

    QUEUED(0, "排队中，预计几秒"),
    CREATED(1, "抢购成功，请尽快支付"),
    FAILED(2, "抢购失败"),
    CANCELLED(3, "超时未支付，已取消"),
    SENDING_UNKNOWN(4, "排队中，正在确认");

    private final int dbCode;
    private final String text;

    SeckillRequestStatus(int dbCode, String text) {
        this.dbCode = dbCode;
        this.text = text;
    }

    public int dbCode() {
        return dbCode;
    }

    public String text() {
        return text;
    }

    public boolean isTerminal() {
        return this == CREATED || this == FAILED || this == CANCELLED;
    }

    public boolean canTransitionTo(SeckillRequestStatus target) {
        switch (this) {
            case QUEUED:
                return target == SENDING_UNKNOWN || target == CREATED
                        || target == FAILED || target == CANCELLED;
            case SENDING_UNKNOWN:
                return target == CREATED || target == FAILED || target == CANCELLED;
            case CREATED:
                return target == CANCELLED;
            default:
                return false;
        }
    }

    public static SeckillRequestStatus fromDb(Integer code) {
        if (code != null) {
            for (SeckillRequestStatus status : values()) {
                if (status.dbCode == code) {
                    return status;
                }
            }
        }
        return FAILED;
    }

    public static SeckillRequestStatus fromName(String name) {
        if (name != null) {
            for (SeckillRequestStatus status : values()) {
                if (status.name().equals(name)) {
                    return status;
                }
            }
        }
        return FAILED;
    }
}
