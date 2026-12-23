package com.hmdp.mq.consumer;

import com.hmdp.entity.VoucherOrder;
import com.hmdp.mapper.SeckillRequestMapper;
import com.hmdp.mapper.SeckillVoucherMapper;
import com.hmdp.mapper.VoucherOrderMapper;
import com.hmdp.mq.event.EventEnvelope;
import com.hmdp.mq.event.EventType;
import com.hmdp.mq.event.payload.SeckillOrderRequestedEvent;
import com.hmdp.seckill.OrderTimeoutSender;
import com.hmdp.seckill.SeckillCacheService;
import com.hmdp.seckill.SeckillMetrics;
import com.hmdp.seckill.SeckillRequestService;
import com.hmdp.seckill.SeckillRequestStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.test.util.ReflectionTestUtils;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 迟到消息：核查任务已把请求判失败并回补 Redis 之后，消费者才收到消息。
 */
class SeckillLateMessageTest {

    private final VoucherOrderMapper orderMapper = mock(VoucherOrderMapper.class);
    private final SeckillVoucherMapper voucherMapper = mock(SeckillVoucherMapper.class);
    private final SeckillRequestMapper requestMapper = mock(SeckillRequestMapper.class);
    private final SeckillCacheService cacheService = mock(SeckillCacheService.class);
    private final OrderTimeoutSender timeoutSender = mock(OrderTimeoutSender.class);
    private final SeckillMetrics metrics = mock(SeckillMetrics.class);
    private final SeckillOrderConsumer consumer = new SeckillOrderConsumer();

    @BeforeEach
    void wire() {
        SeckillRequestService requestService = new SeckillRequestService();
        ReflectionTestUtils.setField(requestService, "mapper", requestMapper);
        ReflectionTestUtils.setField(consumer, "voucherOrderMapper", orderMapper);
        ReflectionTestUtils.setField(consumer, "seckillVoucherMapper", voucherMapper);
        ReflectionTestUtils.setField(consumer, "requestService", requestService);
        ReflectionTestUtils.setField(consumer, "cacheService", cacheService);
        ReflectionTestUtils.setField(consumer, "timeoutSender", timeoutSender);
        ReflectionTestUtils.setField(consumer, "metrics", metrics);
    }

    @Test
    void failedRequestIsNotTurnedIntoOrder() {
        assertIgnored(SeckillRequestStatus.FAILED);
    }

    @Test
    void cancelledRequestIsNotTurnedIntoOrder() {
        assertIgnored(SeckillRequestStatus.CANCELLED);
    }

    @Test
    void queuedRequestStillCreatesOrder() {
        assertCreated(SeckillRequestStatus.QUEUED);
    }

    @Test
    void sendingUnknownRequestStillCreatesOrder() {
        assertCreated(SeckillRequestStatus.SENDING_UNKNOWN);
    }

    private void assertIgnored(SeckillRequestStatus status) {
        when(requestMapper.lockStatus("r-1")).thenReturn(status.dbCode());

        consumeOnce();

        // 不扣 MySQL 库存、不建订单，也不重复回补 Redis
        verifyNoInteractions(voucherMapper, orderMapper, cacheService, timeoutSender);
        verify(metrics).recordOrder("REQUEST_CLOSED");
    }

    private void assertCreated(SeckillRequestStatus status) {
        when(requestMapper.lockStatus("r-1")).thenReturn(status.dbCode());
        when(voucherMapper.deductStock(10L)).thenReturn(1);

        consumeOnce();

        // 必须先锁请求行，再扣库存和落单
        InOrder order = inOrder(requestMapper, voucherMapper, orderMapper);
        order.verify(requestMapper).lockStatus("r-1");
        order.verify(voucherMapper).deductStock(10L);
        order.verify(orderMapper).insert(any(VoucherOrder.class));
        order.verify(requestMapper).markCreated(eq("r-1"), anyLong());
    }

    private void consumeOnce() {
        EventEnvelope<SeckillOrderRequestedEvent> event = EventEnvelope.of(
                EventType.SECKILL_ORDER_REQUESTED, "p", 1L,
                new SeckillOrderRequestedEvent("r-1", 1L, 10L, "127.0.0.1"), "tr-1");
        consumer.handle(event, new ConsumeContext("g", "m-1", "t", "tag", 0, "tr-1", 0L));
    }
}
