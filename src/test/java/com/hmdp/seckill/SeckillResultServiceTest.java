package com.hmdp.seckill;

import com.hmdp.entity.SeckillRequest;
import com.hmdp.entity.VoucherOrder;
import com.hmdp.mapper.VoucherOrderMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SeckillResultServiceTest {

    @Mock
    private SeckillCacheService cacheService;

    @Mock
    private SeckillRequestService requestService;

    @Mock
    private VoucherOrderMapper orderMapper;

    @InjectMocks
    private SeckillResultService service;

    @Test
    void cacheHitIsEnrichedToPaid() {
        Map<String, String> cache = new HashMap<>();
        cache.put("status", "CREATED");
        cache.put("userId", "1");
        cache.put("orderId", "10");
        when(cacheService.getRequest("r-1")).thenReturn(cache);

        VoucherOrder order = new VoucherOrder();
        order.setId(10L);
        order.setStatus(2);
        when(orderMapper.selectById(10L)).thenReturn(order);

        SeckillResultVO result = service.query("r-1", 1L);
        assertEquals("PAID", result.getStatus());
    }

    @Test
    void dbFallbackIsBackfilled() {
        when(cacheService.getRequest("r-2")).thenReturn(new HashMap<>());
        SeckillRequest request = new SeckillRequest();
        request.setRequestId("r-2");
        request.setUserId(1L);
        request.setVoucherId(100L);
        request.setStatus(1);
        request.setOrderId(20L);
        when(requestService.get("r-2")).thenReturn(request);

        VoucherOrder order = new VoucherOrder();
        order.setId(20L);
        order.setStatus(1);
        when(orderMapper.selectById(20L)).thenReturn(order);

        SeckillResultVO result = service.query("r-2", 1L);
        assertEquals("CREATED", result.getStatus());
        assertEquals(20L, result.getOrderId());
        verify(cacheService).backfill(request);
    }

    @Test
    void otherUserIsRejected() {
        Map<String, String> cache = new HashMap<>();
        cache.put("status", "QUEUED");
        cache.put("userId", "2");
        when(cacheService.getRequest("r-3")).thenReturn(cache);

        assertThrows(SeckillAccessDeniedException.class, () -> service.query("r-3", 1L));
    }

    @Test
    void missingRequestReturnsNull() {
        when(cacheService.getRequest("r-4")).thenReturn(new HashMap<>());
        when(requestService.get("r-4")).thenReturn(null);
        when(orderMapper.findByRequestId("r-4")).thenReturn(null);
        assertNull(service.query("r-4", 1L));
    }
}
