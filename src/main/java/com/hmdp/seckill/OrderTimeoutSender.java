package com.hmdp.seckill;

import com.hmdp.mq.constant.MqConstants;
import com.hmdp.mq.event.EventEnvelope;
import com.hmdp.mq.event.EventType;
import com.hmdp.mq.event.payload.OrderTimeoutCheckEvent;
import com.hmdp.mq.producer.MessageProducer;
import com.hmdp.mq.producer.SendOutcome;
import com.hmdp.mq.support.TraceContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;

/**
 * 订单创建后发送延迟检查消息。
 * RocketMQ 4.x 协议使用固定延迟级别，5 分钟对应 level 9；测试环境可配成 level 3（10 秒）。
 */
@Slf4j
@Component
public class OrderTimeoutSender {

    @Value("${hmdp.seckill.timeout-delay-level:9}")
    private int delayLevel;

    @Resource
    private MessageProducer producer;

    public SendOutcome send(OrderTimeoutCheckEvent payload, Long userId) {
        EventEnvelope<OrderTimeoutCheckEvent> event = EventEnvelope.of(
                EventType.ORDER_TIMEOUT_CHECK, "hmdp-order-service", userId, payload, TraceContext.currentTraceId());
        SendOutcome outcome = producer.sendDelay(MqConstants.Topics.ORDER_TIMEOUT, MqConstants.Tags.CHECK,
                String.valueOf(payload.getOrderId()), event, delayLevel);
        if (!outcome.isOk()) {
            log.warn("发送订单超时检查消息失败 orderId={} delayLevel={} outcome={}",
                    payload.getOrderId(), delayLevel, outcome);
        }
        return outcome;
    }
}
