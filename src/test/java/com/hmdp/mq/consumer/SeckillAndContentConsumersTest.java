package com.hmdp.mq.consumer;

import com.hmdp.agent.AgentMetrics;
import com.hmdp.entity.VoucherOrder;
import com.hmdp.internal.rag.RagSyncClient;
import com.hmdp.mapper.SeckillVoucherMapper;
import com.hmdp.mapper.VoucherOrderMapper;
import com.hmdp.mq.event.EventEnvelope;
import com.hmdp.mq.event.EventType;
import com.hmdp.mq.event.payload.ContentChangedEvent;
import com.hmdp.mq.event.payload.OrderTimeoutCheckEvent;
import com.hmdp.mq.event.payload.SeckillOrderRequestedEvent;
import com.hmdp.profile.UserBehaviorPublisher;
import com.hmdp.seckill.OrderTimeoutSender;
import com.hmdp.seckill.SeckillCacheService;
import com.hmdp.seckill.SeckillCancelService;
import com.hmdp.seckill.SeckillMetrics;
import com.hmdp.seckill.SeckillRequestService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * M7-01：补全 SeckillOrderConsumer、OrderTimeoutConsumer、ContentChangeConsumer 边界单测。
 */
@ExtendWith(MockitoExtension.class)
class SeckillAndContentConsumersTest {

    @Mock
    private VoucherOrderMapper voucherOrderMapper;
    @Mock
    private SeckillVoucherMapper seckillVoucherMapper;
    @Mock
    private SeckillRequestService requestService;
    @Mock
    private SeckillCacheService cacheService;
    @Mock
    private OrderTimeoutSender timeoutSender;
    @Mock
    private UserBehaviorPublisher behaviorPublisher;
    @Mock
    private SeckillCancelService cancelService;
    @Mock
    private RagSyncClient ragSyncClient;

    private static ConsumeContext ctx(int reconsumeTimes) {
        return new ConsumeContext("msg-1", "t", "tag", "k", reconsumeTimes, "tr-1", System.currentTimeMillis());
    }

    @Test
    void seckillOrderConsumerCoversSuccessStockShortageDuplicateAndExhausted() {
        SimpleMeterRegistry reg = new SimpleMeterRegistry();
        SeckillMetrics metrics = new SeckillMetrics(reg);
        SeckillOrderConsumer consumer = new SeckillOrderConsumer();
        ReflectionTestUtils.setField(consumer, "voucherOrderMapper", voucherOrderMapper);
        ReflectionTestUtils.setField(consumer, "seckillVoucherMapper", seckillVoucherMapper);
        ReflectionTestUtils.setField(consumer, "requestService", requestService);
        ReflectionTestUtils.setField(consumer, "cacheService", cacheService);
        ReflectionTestUtils.setField(consumer, "timeoutSender", timeoutSender);
        ReflectionTestUtils.setField(consumer, "metrics", metrics);
        ReflectionTestUtils.setField(consumer, "userBehaviorPublisher", behaviorPublisher);

        ConsumeContext ctx = ctx(0);
        EventEnvelope<SeckillOrderRequestedEvent> env = EventEnvelope.of(
                EventType.SECKILL_ORDER_REQUESTED, "p", 1L,
                new SeckillOrderRequestedEvent("r-1", 1L, 10L, "127.0.0.1"), "tr-1");

        // 1) 正常落单
        when(voucherOrderMapper.findActive(1L, 10L)).thenReturn(null);
        when(seckillVoucherMapper.deductStock(10L)).thenReturn(1);
        consumer.handle(env, ctx);
        verify(voucherOrderMapper).insert(any(VoucherOrder.class));
        verify(requestService).markCreated(eq("r-1"), anyLong());

        // 2) 库存不足 -> 置失败并补偿
        when(seckillVoucherMapper.deductStock(10L)).thenReturn(0);
        when(requestService.markFailed("r-1", "STOCK_NOT_ENOUGH")).thenReturn(true);
        consumer.handle(env, ctx);
        verify(cacheService).markFailed("r-1", "STOCK_NOT_ENOUGH");

        // 3) 唯一索引冲突 -> 回补 MySQL 库存并复用已有订单，退还重复预扣的 Redis 库存且保留去重集合
        VoucherOrder dup = new VoucherOrder();
        dup.setId(888L);
        dup.setRequestId("r-old");
        when(seckillVoucherMapper.deductStock(10L)).thenReturn(1);
        doThrow(new DuplicateKeyException("dup")).when(voucherOrderMapper).insert(any(VoucherOrder.class));
        when(voucherOrderMapper.findActive(1L, 10L)).thenReturn(null, dup);
        when(requestService.markCreated("r-1", 888L)).thenReturn(true);
        consumer.handle(env, ctx);
        verify(seckillVoucherMapper).addStock(10L);
        verify(cacheService).refundDuplicateOnce("request:r-1", 10L, 1L);

        // 3b) 前置查到已有活跃订单（新 requestId 绕过丢失的 Redis 去重集合）-> 不扣 MySQL，退还 Redis 预扣库存
        EventEnvelope<SeckillOrderRequestedEvent> env2 = EventEnvelope.of(
                EventType.SECKILL_ORDER_REQUESTED, "p", 1L,
                new SeckillOrderRequestedEvent("r-2", 1L, 10L, "127.0.0.1"), "tr-2");
        when(voucherOrderMapper.findActive(1L, 10L)).thenReturn(dup);
        when(requestService.markCreated("r-2", 888L)).thenReturn(true);
        consumer.handle(env2, ctx);
        verify(cacheService).refundDuplicateOnce("request:r-2", 10L, 1L);

        // 4) 重试耗尽 -> onExhausted 置失败并回补缓存
        when(requestService.markFailed("r-1", "CONSUME_EXHAUSTED")).thenReturn(true);
        consumer.onExhausted(env, ctx, new RuntimeException("db error"));
        verify(cacheService).markFailed("r-1", "CONSUME_EXHAUSTED");
        assertEquals(1.0, reg.get("hmdp.seckill.order").tag("result", "FAILED_EXHAUSTED").counter().count());
    }

    @Test
    void orderTimeoutConsumerCoversNotFoundRetryExhaustedPaidAndCancelled() {
        SimpleMeterRegistry reg = new SimpleMeterRegistry();
        SeckillMetrics metrics = new SeckillMetrics(reg);
        OrderTimeoutConsumer consumer = new OrderTimeoutConsumer();
        ReflectionTestUtils.setField(consumer, "voucherOrderMapper", voucherOrderMapper);
        ReflectionTestUtils.setField(consumer, "cancelService", cancelService);
        ReflectionTestUtils.setField(consumer, "requestService", requestService);
        ReflectionTestUtils.setField(consumer, "cacheService", cacheService);
        ReflectionTestUtils.setField(consumer, "metrics", metrics);

        EventEnvelope<OrderTimeoutCheckEvent> env = EventEnvelope.of(
                EventType.ORDER_TIMEOUT_CHECK, "p", 1L,
                new OrderTimeoutCheckEvent(99L, "r-99", 1L, 10L), "tr-t");

        // 订单未落库且重试 < 3 -> 抛异常重投
        when(voucherOrderMapper.selectById(99L)).thenReturn(null);
        assertThrows(IllegalStateException.class, () -> consumer.handle(env, ctx(1)));

        // 重试 >= 3 仍未找到 -> 置失败并回补
        when(requestService.markFailed("r-99", "ORDER_NOT_FOUND")).thenReturn(true);
        consumer.handle(env, ctx(3));
        verify(cacheService).markFailed("r-99", "ORDER_NOT_FOUND");

        // 已支付跳过
        VoucherOrder paid = new VoucherOrder();
        paid.setId(99L);
        paid.setStatus(2);
        when(voucherOrderMapper.selectById(99L)).thenReturn(paid);
        consumer.handle(env, ctx(0));
        assertEquals(1.0, reg.get("hmdp.seckill.cancel").tag("result", "SKIPPED").counter().count());

        // 未支付取消
        VoucherOrder unpaid = new VoucherOrder();
        unpaid.setId(99L);
        unpaid.setStatus(1);
        when(voucherOrderMapper.selectById(99L)).thenReturn(unpaid);
        when(cancelService.cancelOrder(99L, "PAY_TIMEOUT")).thenReturn(true);
        consumer.handle(env, ctx(0));
        assertEquals(1.0, reg.get("hmdp.seckill.cancel").tag("result", "CANCELLED").counter().count());
    }

    @Test
    void contentChangeConsumerRecordsMetricsAndPropagatesFailure() {
        SimpleMeterRegistry reg = new SimpleMeterRegistry();
        AgentMetrics metrics = new AgentMetrics(reg);
        ContentChangeConsumer consumer = new ContentChangeConsumer();
        ReflectionTestUtils.setField(consumer, "ragSyncClient", ragSyncClient);
        ReflectionTestUtils.setField(consumer, "agentMetrics", metrics);

        EventEnvelope<ContentChangedEvent> env = EventEnvelope.of(
                EventType.CONTENT_CHANGED, "p", 0L, new ContentChangedEvent("shop", 1L, "UPSERT"), "tr-c");
        consumer.handle(env, ctx(0));
        assertEquals(1.0, reg.get("hmdp.rag.sync").tag("result", "ok").counter().count());

        doThrow(new RuntimeException("python down")).when(ragSyncClient).sync("shop", 1L, "UPSERT");
        assertThrows(RuntimeException.class, () -> consumer.handle(env, ctx(0)));
        assertEquals(1.0, reg.get("hmdp.rag.sync").tag("result", "failed").counter().count());
    }
}
