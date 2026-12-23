package com.hmdp.seckill;

import com.hmdp.dto.UserDTO;
import com.hmdp.entity.SeckillVoucher;
import com.hmdp.mq.producer.MessageProducer;
import com.hmdp.mq.producer.SendOutcome;
import com.hmdp.service.ISeckillVoucherService;
import com.hmdp.service.impl.VoucherOrderServiceImpl;
import com.hmdp.utils.UserHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class VoucherOrderServiceImplTest {

    @Mock
    private SeckillRedisService redisService;

    @Mock
    private ISeckillVoucherService seckillVoucherService;

    @Mock
    private SeckillRequestService requestService;

    @Mock
    private SeckillCacheService cacheService;

    @Mock
    private SeckillStockService stockService;

    @Mock
    private MessageProducer producer;

    @Mock
    private SeckillMetrics metrics;

    private VoucherOrderServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new VoucherOrderServiceImpl();
        ReflectionTestUtils.setField(service, "redisService", redisService);
        ReflectionTestUtils.setField(service, "seckillVoucherService", seckillVoucherService);
        ReflectionTestUtils.setField(service, "requestService", requestService);
        ReflectionTestUtils.setField(service, "cacheService", cacheService);
        ReflectionTestUtils.setField(service, "stockService", stockService);
        ReflectionTestUtils.setField(service, "producer", producer);
        ReflectionTestUtils.setField(service, "metrics", metrics);

        UserDTO user = new UserDTO();
        user.setId(1L);
        UserHolder.saveUser(user);

        SeckillVoucher voucher = new SeckillVoucher();
        voucher.setVoucherId(100L);
        voucher.setStock(10);
        voucher.setBeginTime(LocalDateTime.now().minusMinutes(1));
        voucher.setEndTime(LocalDateTime.now().plusMinutes(10));
        lenient().when(seckillVoucherService.getById(100L)).thenReturn(voucher);
        lenient().when(stockService.ensureStock(100L)).thenReturn(10);
    }

    @AfterEach
    void tearDown() {
        UserHolder.removeUser();
    }

    @Test
    void rateLimitedReturns429() {
        when(redisService.acquireRate("1.1.1.1")).thenReturn(false);

        SeckillSubmitResult result = service.seckillVoucher(100L, "1.1.1.1");

        assertEquals(429, result.getHttpStatus());
        assertFalse(result.isAccepted());
        verify(redisService, never()).preDeduct(anyLong(), anyLong());
    }

    @Test
    void acceptedRequestReturns202AndKeepsStockDeducted() {
        when(redisService.acquireRate("1.1.1.1")).thenReturn(true);
        when(redisService.preDeduct(100L, 1L)).thenReturn(0);
        when(producer.send(anyString(), anyString(), anyString(), any(), anyLong()))
                .thenReturn(SendOutcome.ok("msg-1", 1));

        SeckillSubmitResult result = service.seckillVoucher(100L, "1.1.1.1");

        assertTrue(result.isAccepted());
        assertEquals(202, result.getHttpStatus());
        assertEquals("QUEUED", result.getStatus());
        verify(requestService).createQueued(anyString(), eq(1L), eq(100L));
        verify(cacheService).saveQueuedAndBind(anyString(), eq(1L), eq(100L));
        verify(cacheService, never()).compensateOnce(anyString(), anyLong(), anyLong());
    }

    @Test
    void sendFailedCompensatesAndReturns503() {
        when(redisService.acquireRate("1.1.1.1")).thenReturn(true);
        when(redisService.preDeduct(100L, 1L)).thenReturn(0);
        when(producer.send(anyString(), anyString(), anyString(), any(), anyLong()))
                .thenReturn(SendOutcome.failed(1, "broker rejected"));

        SeckillSubmitResult result = service.seckillVoucher(100L, "1.1.1.1");

        assertEquals(503, result.getHttpStatus());
        verify(requestService).markFailed(anyString(), eq("SEND_FAILED"));
        verify(cacheService).compensateOnce(anyString(), eq(100L), eq(1L));
        verify(cacheService).unbindRequest(1L, 100L);
    }

    @Test
    void sendUnknownReturns202WithoutCompensation() {
        when(redisService.acquireRate("1.1.1.1")).thenReturn(true);
        when(redisService.preDeduct(100L, 1L)).thenReturn(0);
        when(producer.send(anyString(), anyString(), anyString(), any(), anyLong()))
                .thenReturn(SendOutcome.unknown(500, "timeout"));

        SeckillSubmitResult result = service.seckillVoucher(100L, "1.1.1.1");

        assertTrue(result.isAccepted());
        assertEquals("SENDING_UNKNOWN", result.getStatus());
        verify(requestService).markSendingUnknown(anyString());
        verify(cacheService, never()).compensateOnce(anyString(), anyLong(), anyLong());
    }

    @Test
    void repeatClickReturnsExistingRequestWithoutDeducting() {
        when(redisService.acquireRate("1.1.1.1")).thenReturn(true);
        Map<String, String> cache = new HashMap<>();
        cache.put("status", "QUEUED");
        cache.put("userId", "1");
        when(cacheService.getBoundRequestId(1L, 100L)).thenReturn("r-existing");
        when(cacheService.getRequest("r-existing")).thenReturn(cache);

        SeckillSubmitResult result = service.seckillVoucher(100L, "1.1.1.1");

        assertTrue(result.isAccepted());
        assertEquals("r-existing", result.getRequestId());
        verify(redisService, never()).preDeduct(anyLong(), anyLong());
        verify(producer, never()).send(anyString(), anyString(), anyString(), any(), anyLong());
    }

    @Test
    void stockNotEnoughReturnsBusinessFailure() {
        when(redisService.acquireRate("1.1.1.1")).thenReturn(true);
        when(redisService.preDeduct(100L, 1L)).thenReturn(-2);

        SeckillSubmitResult result = service.seckillVoucher(100L, "1.1.1.1");

        assertEquals(200, result.getHttpStatus());
        assertFalse(result.isAccepted());
        assertEquals("库存不足", result.getMessage());
    }
}
