package com.hmdp.mq.consumer;

import com.hmdp.entity.VoucherOrder;
import com.hmdp.mapper.VoucherOrderMapper;
import com.hmdp.mq.constant.MqConstants;
import com.hmdp.mq.event.EventEnvelope;
import com.hmdp.mq.event.payload.OrderTimeoutCheckEvent;
import com.hmdp.seckill.AfterCommit;
import com.hmdp.seckill.SeckillCacheService;
import com.hmdp.seckill.SeckillCancelService;
import com.hmdp.seckill.SeckillMetrics;
import com.hmdp.seckill.SeckillRequestService;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;

/**
 * 订单超时消费者（M2-07）。
 *
 * 防重复补偿的核心是 cancelOrder 里的 CAS：UPDATE ... WHERE id=? AND status=1。
 * 延迟消息重复投递、或与兜底扫描同时到达，也只有一个能把订单取消掉。
 */
@Slf4j
@Component
@RocketMQMessageListener(
        topic = MqConstants.Topics.ORDER_TIMEOUT,
        consumerGroup = MqConstants.Groups.TIMEOUT,
        selectorExpression = MqConstants.Tags.CHECK,
        consumeThreadNumber = 20,
        maxReconsumeTimes = MqConstants.MAX_RECONSUME_TIMES)
public class OrderTimeoutConsumer extends AbstractEventConsumer<OrderTimeoutCheckEvent> {

    @Resource
    private VoucherOrderMapper voucherOrderMapper;

    @Resource
    private SeckillCancelService cancelService;

    @Resource
    private SeckillRequestService requestService;

    @Resource
    private SeckillCacheService cacheService;

    @Resource
    private SeckillMetrics metrics;

    public OrderTimeoutConsumer() {
        super(OrderTimeoutCheckEvent.class, MqConstants.Groups.TIMEOUT);
    }

    @Override
    protected void handle(EventEnvelope<OrderTimeoutCheckEvent> event, ConsumeContext context) {
        OrderTimeoutCheckEvent payload = event.getPayload();
        if (payload == null || payload.getOrderId() == null) {
            throw new IllegalArgumentException("超时检查事件缺少 orderId");
        }

        VoucherOrder order = voucherOrderMapper.selectById(payload.getOrderId());
        if (order == null) {
            // 消息乱序：订单还没落库，前 3 次重试，之后按失败收尾，避免无限重投
            if (context.getReconsumeTimes() < 3) {
                throw new IllegalStateException("订单尚未落库 orderId=" + payload.getOrderId());
            }
            boolean changed = requestService.markFailed(payload.getRequestId(), "ORDER_NOT_FOUND");
            if (changed) {
                AfterCommit.run(() -> {
                    cacheService.markFailed(payload.getRequestId(), "ORDER_NOT_FOUND");
                    cacheService.compensateOnce("request:" + payload.getRequestId(),
                            payload.getVoucherId(), payload.getUserId());
                    cacheService.unbindRequest(payload.getUserId(), payload.getVoucherId());
                });
            }
            metrics.recordCancel("ORDER_NOT_FOUND");
            log.error("超时检查找不到订单，已置失败 orderId={} requestId={}",
                    payload.getOrderId(), payload.getRequestId());
            return;
        }

        if (order.getStatus() == null || order.getStatus() != 1) {
            metrics.recordCancel("SKIPPED");
            return;
        }

        boolean cancelled = cancelService.cancelOrder(order.getId(), "PAY_TIMEOUT");
        metrics.recordCancel(cancelled ? "CANCELLED" : "SKIPPED");
    }
}
