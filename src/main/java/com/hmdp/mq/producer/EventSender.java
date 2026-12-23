package com.hmdp.mq.producer;

import com.hmdp.mq.event.EventEnvelope;

/**
 * 事件发送抽象。
 * 生产实现是 MessageProducer；outbox 依赖该接口，便于在不启动真实 Broker 的情况下验证重试状态机。
 */
public interface EventSender {

    SendOutcome send(String topic, String tag, String key, EventEnvelope<?> event);
}
