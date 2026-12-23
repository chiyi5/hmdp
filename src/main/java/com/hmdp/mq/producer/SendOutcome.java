package com.hmdp.mq.producer;

/**
 * 发送结果三态：成功、明确失败、结果未知。
 *
 * 关键区分 FAILED 与 UNKNOWN：
 * - FAILED：Broker 明确拒绝（如消息过大、权限/参数错误），可以安全补偿；
 * - UNKNOWN：连接中断、超时等，消息可能已经写入 Broker，禁止直接补偿，只能靠业务幂等或结果查询收敛。
 */
public final class SendOutcome {

    public enum Status {
        SEND_OK, SEND_FAILED, SEND_UNKNOWN
    }

    private final Status status;
    private final String messageId;
    private final long latencyMs;
    private final String error;

    private SendOutcome(Status status, String messageId, long latencyMs, String error) {
        this.status = status;
        this.messageId = messageId;
        this.latencyMs = latencyMs;
        this.error = error;
    }

    public static SendOutcome ok(String messageId, long latencyMs) {
        return new SendOutcome(Status.SEND_OK, messageId, latencyMs, null);
    }

    public static SendOutcome failed(long latencyMs, String error) {
        return new SendOutcome(Status.SEND_FAILED, null, latencyMs, error);
    }

    public static SendOutcome unknown(long latencyMs, String error) {
        return new SendOutcome(Status.SEND_UNKNOWN, null, latencyMs, error);
    }

    public Status getStatus() {
        return status;
    }

    public String getMessageId() {
        return messageId;
    }

    public long getLatencyMs() {
        return latencyMs;
    }

    public String getError() {
        return error;
    }

    public boolean isOk() {
        return status == Status.SEND_OK;
    }

    @Override
    public String toString() {
        return "SendOutcome{status=" + status + ", messageId=" + messageId
                + ", latencyMs=" + latencyMs + ", error=" + error + '}';
    }
}
