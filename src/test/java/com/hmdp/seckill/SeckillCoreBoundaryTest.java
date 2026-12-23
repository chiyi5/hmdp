package com.hmdp.seckill;

import com.hmdp.dto.UserDTO;
import com.hmdp.entity.SeckillRequest;
import com.hmdp.entity.SeckillVoucher;
import com.hmdp.mq.producer.MessageProducer;
import com.hmdp.mq.producer.SendOutcome;
import com.hmdp.service.ISeckillVoucherService;
import com.hmdp.service.impl.VoucherOrderServiceImpl;
import com.hmdp.utils.UserHolder;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * M7-01 / M7-07 秒杀核心边界、本地缓存、Pipeline、Lua -1/-3 自愈与指标单测。
 */
@ExtendWith(MockitoExtension.class)
class SeckillCoreBoundaryTest {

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

    private SimpleMeterRegistry meterRegistry;
    private SeckillMetrics metrics;
    private VoucherOrderServiceImpl service;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        metrics = new SeckillMetrics(meterRegistry);
        service = new VoucherOrderServiceImpl();
        ReflectionTestUtils.setField(service, "redisService", redisService);
        ReflectionTestUtils.setField(service, "seckillVoucherService", seckillVoucherService);
        ReflectionTestUtils.setField(service, "requestService", requestService);
        ReflectionTestUtils.setField(service, "cacheService", cacheService);
        ReflectionTestUtils.setField(service, "stockService", stockService);
        ReflectionTestUtils.setField(service, "producer", producer);
        ReflectionTestUtils.setField(service, "metrics", metrics);

        UserDTO u = new UserDTO();
        u.setId(42L);
        UserHolder.saveUser(u);
    }

    @AfterEach
    void tearDown() {
        UserHolder.removeUser();
    }

    @Test
    void voucherWindowCachedLocallyAvoidsRepeatedDbQueries() {
        SeckillVoucher v = activeVoucher(200L);
        when(seckillVoucherService.getById(200L)).thenReturn(v);
        when(redisService.acquireRate(anyString())).thenReturn(true);
        when(redisService.preDeduct(200L, 42L)).thenReturn(-2);

        SeckillSubmitResult r1 = service.seckillVoucher(200L, "10.0.0.1");
        SeckillSubmitResult r2 = service.seckillVoucher(200L, "10.0.0.1");

        assertEquals("库存不足", r1.getMessage());
        assertEquals("库存不足", r2.getMessage());
        // 5 秒本地缓存生效：两次请求只查 1 次 MySQL
        verify(seckillVoucherService, times(1)).getById(200L);
        assertTrue(meterRegistry.get("hmdp.seckill.accept.duration").timer().count() >= 2);
    }

    @Test
    void luaMissingStockRebuildsAndReusesActiveDbRequest() {
        when(seckillVoucherService.getById(201L)).thenReturn(activeVoucher(201L));
        when(redisService.acquireRate(anyString())).thenReturn(true);
        // F8：Redis 清空导致 Lua 返回 -1
        when(redisService.preDeduct(201L, 42L)).thenReturn(-1);
        when(stockService.ensureStock(201L)).thenReturn(10);
        SeckillRequest active = new SeckillRequest();
        active.setRequestId("req-db-existing");
        active.setUserId(42L);
        active.setVoucherId(201L);
        active.setStatus(SeckillRequestStatus.CREATED.dbCode());
        when(requestService.findLatestActive(42L, 201L)).thenReturn(active);

        SeckillSubmitResult result = service.seckillVoucher(201L, "10.0.0.2");

        assertTrue(result.isAccepted());
        assertEquals("req-db-existing", result.getRequestId());
        assertEquals("CREATED", result.getStatus());
        verify(cacheService).backfill(active);
        verify(cacheService).bindRequest(42L, 201L, "req-db-existing");
    }

    @Test
    void luaDuplicateUserFallsBackToDbReuseAndUnstartedEndedRejected() {
        SeckillVoucher future = new SeckillVoucher();
        future.setVoucherId(202L);
        future.setBeginTime(LocalDateTime.now().plusHours(1));
        future.setEndTime(LocalDateTime.now().plusHours(2));
        when(seckillVoucherService.getById(202L)).thenReturn(future);
        when(redisService.acquireRate(anyString())).thenReturn(true);
        assertEquals("秒杀尚未开始", service.seckillVoucher(202L, "10.0.0.3").getMessage());

        SeckillVoucher ended = new SeckillVoucher();
        ended.setVoucherId(203L);
        ended.setBeginTime(LocalDateTime.now().minusHours(2));
        ended.setEndTime(LocalDateTime.now().minusHours(1));
        when(seckillVoucherService.getById(203L)).thenReturn(ended);
        assertEquals("秒杀已结束", service.seckillVoucher(203L, "10.0.0.3").getMessage());

        // -3 并发重复且 reqmap 未命中时，回源 DB 失败则返回不能重复下单
        when(seckillVoucherService.getById(204L)).thenReturn(activeVoucher(204L));
        when(redisService.preDeduct(204L, 42L)).thenReturn(-3);
        when(requestService.findLatestActive(42L, 204L)).thenReturn(null);
        assertEquals("不能重复下单", service.seckillVoucher(204L, "10.0.0.3").getMessage());
    }

    @Test
    void dbInsertFailureCompensatesRedisAndReturns503() {
        when(seckillVoucherService.getById(205L)).thenReturn(activeVoucher(205L));
        when(redisService.acquireRate(anyString())).thenReturn(true);
        when(redisService.preDeduct(205L, 42L)).thenReturn(0);
        org.mockito.Mockito.doThrow(new RuntimeException("mysql down"))
                .when(requestService).createQueued(anyString(), eq(42L), eq(205L));

        SeckillSubmitResult res = service.seckillVoucher(205L, "10.0.0.4");
        assertEquals(503, res.getHttpStatus());
        verify(cacheService).compensateOnce(anyString(), eq(205L), eq(42L));
    }

    @Test
    @SuppressWarnings("unchecked")
    void seckillCacheServiceOperationsAndCompensationIdempotency() {
        StringRedisTemplate tpl = mock(StringRedisTemplate.class);
        HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);
        ValueOperations<String, String> valOps = mock(ValueOperations.class);
        lenient().when(tpl.opsForHash()).thenReturn(hashOps);
        lenient().when(tpl.opsForValue()).thenReturn(valOps);

        SeckillCacheService svc = new SeckillCacheService();
        ReflectionTestUtils.setField(svc, "stringRedisTemplate", tpl);

        svc.saveQueued("r-1", 10L, 20L);
        verify(hashOps).putAll(eq("seckill:request:r-1"), anyMap());

        svc.saveQueuedAndBind("r-2", 10L, 20L);
        verify(tpl).executePipelined(any(RedisCallback.class));

        svc.markSendingUnknown("r-1");
        svc.markCreated("r-1", 999L);
        svc.markFailed("r-1", "ERR");
        svc.markCancelled("r-1", "TIMEOUT");

        SeckillRequest req = new SeckillRequest();
        req.setRequestId("r-3");
        req.setUserId(10L);
        req.setVoucherId(20L);
        req.setOrderId(100L);
        req.setReason("OK");
        req.setStatus(SeckillRequestStatus.CREATED.dbCode());
        svc.backfill(req);

        Map<Object, Object> raw = new HashMap<>();
        raw.put("status", "CREATED");
        when(hashOps.entries("seckill:request:r-3")).thenReturn(raw);
        assertEquals("CREATED", svc.getRequest("r-3").get("status"));

        svc.deleteRequest("r-3");
        svc.bindRequest(10L, 20L, "r-3");
        when(valOps.get("seckill:reqmap:10:20")).thenReturn("r-3");
        assertEquals("r-3", svc.getBoundRequestId(10L, 20L));
        svc.unbindRequest(10L, 20L);

        when(valOps.setIfAbsent(eq("seckill:compensated:request:r-3"), eq("1"), eq(1L), eq(TimeUnit.HOURS)))
                .thenReturn(true, false);
        assertTrue(svc.compensateOnce("request:r-3", 20L, 10L));
        assertFalse(svc.compensateOnce("request:r-3", 20L, 10L));
        verify(tpl, times(1)).execute(any(), anyList(), eq("10"));

        when(valOps.get("seckill:stock:20")).thenReturn("5", (String) null);
        assertEquals(5, svc.getStock(20L));
        assertNull(svc.getStock(20L));

        // 对账补库存：Lua 返回 1 表示已补，返回 0 表示库存已变化
        when(tpl.execute(any(), anyList(), eq("5"), eq("2"))).thenReturn(1L, 0L);
        assertTrue(svc.incrStockIfUnchanged(20L, 5, 2));
        assertFalse(svc.incrStockIfUnchanged(20L, 5, 2));
    }

    @Test
    void seckillMetricsRecordsAllCountersAndTimers() {
        metrics.recordAccept("QUEUED");
        metrics.recordAcceptDuration(12, TimeUnit.MILLISECONDS);
        metrics.recordOrder("CREATED");
        metrics.recordConsumeDuration(35, TimeUnit.MILLISECONDS);
        metrics.recordCancel("CANCELLED");
        metrics.recordReconcile("STOCK_DRIFT", "FIXED");

        assertEquals(1.0, meterRegistry.get("hmdp.seckill.accept").tag("result", "QUEUED").counter().count());
        assertEquals(1.0, meterRegistry.get("hmdp.seckill.order").tag("result", "CREATED").counter().count());
        assertEquals(1.0, meterRegistry.get("hmdp.seckill.cancel").tag("result", "CANCELLED").counter().count());
        assertEquals(1.0, meterRegistry.get("hmdp.seckill.reconcile").tag("type", "STOCK_DRIFT").counter().count());
        assertNotNull(SeckillResultVO.of("r-1", SeckillRequestStatus.QUEUED, null, null));
    }

    private static SeckillVoucher activeVoucher(Long id) {
        SeckillVoucher v = new SeckillVoucher();
        v.setVoucherId(id);
        v.setStock(10);
        v.setBeginTime(LocalDateTime.now().minusMinutes(5));
        v.setEndTime(LocalDateTime.now().plusHours(1));
        return v;
    }
}
