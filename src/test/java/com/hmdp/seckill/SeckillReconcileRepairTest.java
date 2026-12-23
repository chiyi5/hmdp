package com.hmdp.seckill;

import com.hmdp.entity.ReconcileLog;
import com.hmdp.entity.SeckillVoucher;
import com.hmdp.mapper.ReconcileLogMapper;
import com.hmdp.mapper.SeckillVoucherMapper;
import com.hmdp.mapper.VoucherOrderMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 对账误补：Redis 低于 MySQL 时，只有差值稳定才允许补。
 * 场景统一为 Redis=7、MySQL=10、初始库存 10、无订单。
 */
class SeckillReconcileRepairTest {

    private static final long VOUCHER = 10L;

    private final SeckillVoucherMapper voucherMapper = mock(SeckillVoucherMapper.class);
    private final VoucherOrderMapper orderMapper = mock(VoucherOrderMapper.class);
    private final ReconcileLogMapper logMapper = mock(ReconcileLogMapper.class);
    private final SeckillCacheService cacheService = mock(SeckillCacheService.class);
    private final SeckillRequestService requestService = mock(SeckillRequestService.class);
    private final SeckillReconcileService service = new SeckillReconcileService();

    @BeforeEach
    void wire() {
        ReflectionTestUtils.setField(service, "seckillVoucherMapper", voucherMapper);
        ReflectionTestUtils.setField(service, "voucherOrderMapper", orderMapper);
        ReflectionTestUtils.setField(service, "reconcileLogMapper", logMapper);
        ReflectionTestUtils.setField(service, "cacheService", cacheService);
        ReflectionTestUtils.setField(service, "requestService", requestService);
        ReflectionTestUtils.setField(service, "metrics", mock(SeckillMetrics.class));
        ReflectionTestUtils.setField(service, "quietSeconds", 60L);
        ReflectionTestUtils.setField(service, "confirmDelayMs", 0L);
        when(cacheService.getStock(VOUCHER)).thenReturn(7);
        when(voucherMapper.selectById(VOUCHER)).thenReturn(voucher(10));
    }

    @Test
    void inFlightRequestsAreNotRepaired() {
        // 3 个请求还在排队：Redis 已扣 3，MySQL 未扣，差值是正常的
        when(requestService.hasUnsettled(VOUCHER, 60L)).thenReturn(true);

        assertEquals("SKIP_PENDING", reconcile());
        verify(cacheService, never()).incrStockIfUnchanged(anyLong(), anyInt(), anyInt());
    }

    @Test
    void requestAppearingDuringConfirmIsNotRepaired() {
        // 第一次核对时已预扣、记录还没写入；第二次核对时看到了记录
        when(requestService.hasUnsettled(VOUCHER, 60L)).thenReturn(false, true);

        assertEquals("SKIP_PENDING", reconcile());
        verify(cacheService, never()).incrStockIfUnchanged(anyLong(), anyInt(), anyInt());
    }

    @Test
    void mysqlChangedDuringConfirmIsNotRepaired() {
        when(voucherMapper.selectById(VOUCHER)).thenReturn(voucher(7));

        assertEquals("SKIP_CHANGED", reconcile());
        verify(cacheService, never()).incrStockIfUnchanged(anyLong(), anyInt(), anyInt());
    }

    @Test
    void redisChangedBeforeRepairIsReportedAsSkipped() {
        when(cacheService.incrStockIfUnchanged(VOUCHER, 7, 3)).thenReturn(false);

        assertEquals("SKIP_CHANGED", reconcile());
    }

    @Test
    void stableGapIsRepaired() {
        when(cacheService.incrStockIfUnchanged(VOUCHER, 7, 3)).thenReturn(true);

        assertEquals("AUTO_INCR", reconcile());
        verify(cacheService).incrStockIfUnchanged(VOUCHER, 7, 3);
    }

    /** 跑一次对账，返回写入 tb_reconcile_log 的 action。 */
    private String reconcile() {
        assertEquals(ReconcileDiffType.REDIS_LOW, service.reconcileOne(voucher(10)));
        ArgumentCaptor<ReconcileLog> captor = ArgumentCaptor.forClass(ReconcileLog.class);
        verify(logMapper).insert(captor.capture());
        return captor.getValue().getAction();
    }

    private static SeckillVoucher voucher(int stock) {
        SeckillVoucher voucher = new SeckillVoucher();
        voucher.setVoucherId(VOUCHER);
        voucher.setStock(stock);
        voucher.setInitialStock(10);
        return voucher;
    }
}
