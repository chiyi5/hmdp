package com.hmdp.seckill;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.hmdp.entity.ReconcileLog;
import com.hmdp.entity.SeckillVoucher;
import com.hmdp.mapper.ReconcileLogMapper;
import com.hmdp.mapper.SeckillVoucherMapper;
import com.hmdp.mapper.VoucherOrderMapper;
import com.hmdp.mq.support.RedisMutex;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.time.Duration;
import java.util.List;

import static com.hmdp.utils.RedisConstants.LOCK_RECONCILE_STOCK;

/**
 * 库存对账（M2-10）。
 *
 * Redis < MySQL：可能只是消息还在排队（已扣 Redis、未扣 MySQL），
 *                确认没有未落定的请求且差值稳定后，才自动补到 MySQL；
 * Redis > MySQL：可能超卖，只告警不自动扣减；
 * 订单数 > 初始库存：超卖，告警转人工。
 */
@Slf4j
@Service
public class SeckillReconcileService {

    static final String ACTION_AUTO_INCR = "AUTO_INCR";
    /** 还有未落定的请求，差值可能是正常的 */
    static final String ACTION_SKIP_PENDING = "SKIP_PENDING";
    /** 二次核对时数据已变化 */
    static final String ACTION_SKIP_CHANGED = "SKIP_CHANGED";

    @Value("${hmdp.seckill.reconcile-batch:500}")
    private int batchSize;

    /** 最近这段时间内有请求变更，就认为差值还没稳定。 */
    @Value("${hmdp.seckill.reconcile-quiet-seconds:60}")
    private long quietSeconds;

    /** 两次核对之间的等待，用来排除“刚预扣、请求记录还没写入”的瞬间。 */
    @Value("${hmdp.seckill.reconcile-confirm-delay-ms:1000}")
    private long confirmDelayMs;

    @Resource
    private SeckillVoucherMapper seckillVoucherMapper;

    @Resource
    private VoucherOrderMapper voucherOrderMapper;

    @Resource
    private ReconcileLogMapper reconcileLogMapper;

    @Resource
    private SeckillCacheService cacheService;

    @Resource
    private SeckillMetrics metrics;

    @Resource
    private RedisMutex redisMutex;

    @Resource
    private SeckillStockService stockService;

    @Resource
    private SeckillRequestService requestService;

    @Scheduled(fixedDelayString = "${hmdp.seckill.reconcile-interval-ms:600000}",
            initialDelayString = "${hmdp.seckill.reconcile-initial-delay-ms:120000}")
    public void reconcile() {
        String token = redisMutex.tryLock(LOCK_RECONCILE_STOCK, Duration.ofSeconds(180));
        if (token == null) {
            return;
        }
        try {
            List<SeckillVoucher> vouchers = seckillVoucherMapper.selectList(
                    new QueryWrapper<SeckillVoucher>().last("LIMIT " + batchSize));
            for (SeckillVoucher voucher : vouchers) {
                try {
                    reconcileOne(voucher);
                } catch (Exception e) {
                    log.error("对账失败 voucherId={}", voucher.getVoucherId(), e);
                }
            }
        } finally {
            redisMutex.unlock(LOCK_RECONCILE_STOCK, token);
        }
    }

    public ReconcileDiffType reconcileOne(SeckillVoucher voucher) {
        Long voucherId = voucher.getVoucherId();
        Integer redisStock = cacheService.getStock(voucherId);
        if (redisStock == null) {
            // key 缺失不是 OK：先按 MySQL 重建，再记录 MISSING
            Integer rebuilt = stockService.ensureStock(voucherId);
            int mysql = voucher.getStock() == null ? 0 : voucher.getStock();
            String action = rebuilt == null ? "ALERT" : "REBUILT";
            ReconcileLog missingLog = new ReconcileLog();
            missingLog.setVoucherId(voucherId);
            missingLog.setRedisStock(rebuilt == null ? 0 : rebuilt);
            missingLog.setMysqlStock(mysql);
            missingLog.setOrderCount(voucherOrderMapper.countActiveByVoucher(voucherId));
            missingLog.setDiffType(ReconcileDiffType.MISSING.name());
            missingLog.setAction(action);
            reconcileLogMapper.insert(missingLog);
            metrics.recordReconcile(ReconcileDiffType.MISSING.name(), action);
            if (rebuilt == null) {
                log.error("对账发现库存 key 缺失且活动不存在 voucherId={}", voucherId);
            } else {
                log.warn("对账发现库存 key 缺失，已按 MySQL 重建 voucherId={} stock={}", voucherId, rebuilt);
            }
            return ReconcileDiffType.MISSING;
        }
        int mysqlStock = voucher.getStock() == null ? 0 : voucher.getStock();
        int initialStock = voucher.getInitialStock() == null ? mysqlStock : voucher.getInitialStock();
        int orderCount = voucherOrderMapper.countActiveByVoucher(voucherId);

        ReconcileDiffType type = classify(redisStock, mysqlStock, initialStock, orderCount);
        String action = "NONE";
        if (type == ReconcileDiffType.REDIS_LOW && mysqlStock <= initialStock && mysqlStock > redisStock) {
            action = repairRedisLow(voucherId, redisStock, mysqlStock);
            if (ACTION_AUTO_INCR.equals(action)) {
                log.warn("对账自动回补 Redis 库存 voucherId={} redis={} mysql={} orders={}",
                        voucherId, redisStock, mysqlStock, orderCount);
            } else {
                log.info("Redis 低于 MySQL 但尚未稳定，本轮不补 voucherId={} action={} redis={} mysql={}",
                        voucherId, action, redisStock, mysqlStock);
            }
        } else if (type != ReconcileDiffType.OK) {
            action = "ALERT";
            log.error("库存对账异常 voucherId={} type={} redis={} mysql={} initial={} orders={}",
                    voucherId, type, redisStock, mysqlStock, initialStock, orderCount);
        }

        ReconcileLog record = new ReconcileLog();
        record.setVoucherId(voucherId);
        record.setRedisStock(redisStock);
        record.setMysqlStock(mysqlStock);
        record.setOrderCount(orderCount);
        record.setDiffType(type.name());
        record.setAction(action);
        reconcileLogMapper.insert(record);
        metrics.recordReconcile(type.name(), action);
        return type;
    }

    /**
     * 只修“真的丢了”的库存：没有未落定的请求，且隔一会儿再看差值完全没变。
     * 不满足就留给下一轮，宁可晚补，不可误补。
     */
    private String repairRedisLow(Long voucherId, int redisStock, int mysqlStock) {
        if (requestService.hasUnsettled(voucherId, quietSeconds)) {
            return ACTION_SKIP_PENDING;
        }
        try {
            Thread.sleep(confirmDelayMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ACTION_SKIP_CHANGED;
        }
        // 传入的 voucher 是本轮开始时批量查的，这里必须重新读
        SeckillVoucher latest = seckillVoucherMapper.selectById(voucherId);
        if (latest == null || latest.getStock() == null || latest.getStock() != mysqlStock) {
            return ACTION_SKIP_CHANGED;
        }
        if (requestService.hasUnsettled(voucherId, quietSeconds)) {
            return ACTION_SKIP_PENDING;
        }
        // Redis 是否变化由 Lua 原子判断
        return cacheService.incrStockIfUnchanged(voucherId, redisStock, mysqlStock - redisStock)
                ? ACTION_AUTO_INCR : ACTION_SKIP_CHANGED;
    }

    /**
     * 纯函数，便于单测覆盖四种差异。
     */
    public static ReconcileDiffType classify(int redisStock, int mysqlStock, int initialStock, int orderCount) {
        if (orderCount > initialStock) {
            return ReconcileDiffType.OVER_SOLD;
        }
        if (redisStock < mysqlStock) {
            return ReconcileDiffType.REDIS_LOW;
        }
        if (redisStock > mysqlStock) {
            return ReconcileDiffType.REDIS_HIGH;
        }
        if (mysqlStock != initialStock - orderCount) {
            return ReconcileDiffType.MYSQL_MISMATCH;
        }
        return ReconcileDiffType.OK;
    }
}
