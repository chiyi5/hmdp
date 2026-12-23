package com.hmdp.seckill;

import com.hmdp.entity.VoucherOrder;
import com.hmdp.mapper.SeckillVoucherMapper;
import com.hmdp.mapper.VoucherOrderMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SeckillCancelServiceTest {

    @Mock
    private VoucherOrderMapper orderMapper;

    @Mock
    private SeckillVoucherMapper seckillVoucherMapper;

    @Mock
    private SeckillRequestService requestService;

    @Mock
    private SeckillCacheService cacheService;

    @Mock
    private SeckillMetrics metrics;

    @InjectMocks
    private SeckillCancelService service;

    @Test
    void casSuccessCompensatesOnce() {
        VoucherOrder order = new VoucherOrder();
        order.setId(5L);
        order.setUserId(1L);
        order.setVoucherId(100L);
        order.setStatus(1);
        order.setRequestId("r-5");
        when(orderMapper.selectById(5L)).thenReturn(order);
        when(orderMapper.cancelIfUnpaid(5L)).thenReturn(1);
        when(requestService.markCancelled("r-5", "PAY_TIMEOUT")).thenReturn(true);

        assertTrue(service.cancelOrder(5L, "PAY_TIMEOUT"));

        verify(seckillVoucherMapper).addStock(100L);
        verify(cacheService).compensateOnce("order:5", 100L, 1L);
        verify(cacheService).markCancelled("r-5", "PAY_TIMEOUT");
        verify(cacheService).unbindRequest(1L, 100L);
    }

    @Test
    void casFailureDoesNotCompensate() {
        VoucherOrder order = new VoucherOrder();
        order.setId(6L);
        order.setStatus(1);
        when(orderMapper.selectById(6L)).thenReturn(order);
        when(orderMapper.cancelIfUnpaid(6L)).thenReturn(0);

        assertFalse(service.cancelOrder(6L, "PAY_TIMEOUT"));
        verify(seckillVoucherMapper, never()).addStock(100L);
        verify(cacheService, never()).compensateOnce("order:6", 100L, 1L);
    }

    @Test
    void paidOrderIsSkipped() {
        VoucherOrder order = new VoucherOrder();
        order.setId(7L);
        order.setStatus(2);
        when(orderMapper.selectById(7L)).thenReturn(order);

        assertFalse(service.cancelOrder(7L, "PAY_TIMEOUT"));
        verify(orderMapper, never()).cancelIfUnpaid(7L);
    }
}
