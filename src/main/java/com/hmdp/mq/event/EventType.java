package com.hmdp.mq.event;

/**
 * 业务事件类型，与 Tag 解耦。
 * code() 写入 EventEnvelope.eventType，消费方按 code 路由业务处理。
 */
public enum EventType {

    /** 秒杀订单已受理，进入异步排队 */
    SECKILL_ORDER_REQUESTED,
    /** 订单超时检查（延迟消息） */
    ORDER_TIMEOUT_CHECK,
    /** 内容变更，触发 RAG 增量索引 */
    CONTENT_CHANGED,
    /** 用户行为，用于画像 */
    USER_BEHAVIOR,
    /** Agent 工具调用审计 */
    AGENT_AUDIT;

    public String code() {
        return name();
    }

    public static EventType fromCode(String code) {
        for (EventType type : values()) {
            if (type.name().equals(code)) {
                return type;
            }
        }
        throw new IllegalArgumentException("未知事件类型：" + code);
    }
}
