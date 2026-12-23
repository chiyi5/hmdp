package com.hmdp.seckill;

import com.hmdp.entity.SeckillVoucher;
import com.hmdp.mapper.SeckillVoucherMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SeckillStockServiceTest {

    @Mock
    private SeckillVoucherMapper seckillVoucherMapper;

    @Mock
    private SeckillRequestService requestService;

    @Mock
    private StringRedisTemplate stringRedisTemplate;

    @Mock
    private ValueOperations<String, String> valueOperations;

    @InjectMocks
    private SeckillStockService service;

    @Test
    void existingKeyIsReturnedWithoutDb() {
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get("seckill:stock:1")).thenReturn("5");

        assertEquals(5, service.ensureStock(1L));
        verify(seckillVoucherMapper, never()).selectById(1L);
    }

    @Test
    void missingKeyIsRebuiltFromMysql() {
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get("seckill:stock:2")).thenReturn(null);
        SeckillVoucher voucher = new SeckillVoucher();
        voucher.setVoucherId(2L);
        voucher.setStock(7);
        when(seckillVoucherMapper.selectById(2L)).thenReturn(voucher);
        when(valueOperations.setIfAbsent("seckill:stock:2", "7", 2, TimeUnit.DAYS)).thenReturn(true);

        assertEquals(7, service.ensureStock(2L));
    }

    @Test
    void rebuildSubtractsInFlightRequests() {
        // MySQL 还有 10 件，但 3 个请求已预扣、正在排队，只能再放 7 个人
        assertRebuilt(4L, 10, 3, 7);
    }

    @Test
    void rebuildNeverGoesNegative() {
        assertRebuilt(5L, 2, 3, 0);
    }

    @Test
    void inFlightIsCountedBeforeReadingMysqlStock() {
        assertRebuilt(6L, 10, 3, 7);

        InOrder order = inOrder(requestService, seckillVoucherMapper);
        order.verify(requestService).countInFlight(6L);
        order.verify(seckillVoucherMapper).selectById(6L);
    }

    private void assertRebuilt(long voucherId, int mysqlStock, int inFlight, int expected) {
        String key = "seckill:stock:" + voucherId;
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get(key)).thenReturn(null);
        when(requestService.countInFlight(voucherId)).thenReturn(inFlight);
        SeckillVoucher voucher = new SeckillVoucher();
        voucher.setVoucherId(voucherId);
        voucher.setStock(mysqlStock);
        when(seckillVoucherMapper.selectById(voucherId)).thenReturn(voucher);
        when(valueOperations.setIfAbsent(key, String.valueOf(expected), 2, TimeUnit.DAYS)).thenReturn(true);

        assertEquals(expected, service.ensureStock(voucherId));
    }

    @Test
    void unknownVoucherReturnsNull() {
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get("seckill:stock:3")).thenReturn(null);
        when(seckillVoucherMapper.selectById(3L)).thenReturn(null);

        assertNull(service.ensureStock(3L));
    }

    @Test
    @SuppressWarnings("unchecked")
    void rebuildAlsoRestoresActiveAndInFlightUsersToDedupSet() {
        com.hmdp.mapper.VoucherOrderMapper orderMapper = org.mockito.Mockito.mock(com.hmdp.mapper.VoucherOrderMapper.class);
        org.springframework.data.redis.core.SetOperations<String, String> setOps =
                org.mockito.Mockito.mock(org.springframework.data.redis.core.SetOperations.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "voucherOrderMapper", orderMapper);

        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        when(stringRedisTemplate.opsForSet()).thenReturn(setOps);
        when(valueOperations.get("seckill:stock:8")).thenReturn(null);
        when(requestService.countInFlight(8L)).thenReturn(1);
        when(requestService.findInFlightUserIds(8L)).thenReturn(java.util.Collections.singletonList(101L));
        when(orderMapper.findActiveUserIdsByVoucher(8L)).thenReturn(java.util.Collections.singletonList(202L));
        SeckillVoucher voucher = new SeckillVoucher();
        voucher.setVoucherId(8L);
        voucher.setStock(5);
        when(seckillVoucherMapper.selectById(8L)).thenReturn(voucher);
        when(valueOperations.setIfAbsent("seckill:stock:8", "4", 2, TimeUnit.DAYS)).thenReturn(true);

        assertEquals(4, service.ensureStock(8L));
        verify(setOps).add("seckill:user:8", "101", "202");
        verify(stringRedisTemplate).expire("seckill:user:8", 2L, TimeUnit.DAYS);
    }
}
