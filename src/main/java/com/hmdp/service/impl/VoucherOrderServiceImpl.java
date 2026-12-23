package com.hmdp.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.dto.UserDTO;
import com.hmdp.entity.SeckillRequest;
import com.hmdp.entity.SeckillVoucher;
import com.hmdp.entity.VoucherOrder;
import com.hmdp.mapper.VoucherOrderMapper;
import com.hmdp.mq.constant.MqConstants;
import com.hmdp.mq.event.EventEnvelope;
import com.hmdp.mq.event.EventType;
import com.hmdp.mq.event.Ulid;
import com.hmdp.mq.event.payload.SeckillOrderRequestedEvent;
import com.hmdp.mq.producer.MessageProducer;
import com.hmdp.mq.producer.SendOutcome;
import com.hmdp.mq.support.TraceContext;
import com.hmdp.seckill.SeckillCacheService;
import com.hmdp.seckill.SeckillMetrics;
import com.hmdp.seckill.SeckillRedisService;
import com.hmdp.seckill.SeckillRequestService;
import com.hmdp.seckill.SeckillRequestStatus;
import com.hmdp.seckill.SeckillStockService;
import com.hmdp.seckill.SeckillSubmitResult;
import com.hmdp.service.ISeckillVoucherService;
import com.hmdp.service.IVoucherOrderService;
import com.hmdp.utils.UserHolder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * 秒杀接单（M2-03/04 + M7-07 性能调优）：
 * 限流 → 时间窗(5s本地缓存) → Redis reqmap 复用 → Lua 预扣 → 落请求记录 → Pipeline 写缓存 → 500ms 同步发送。
 *
 * M7-07 调优要点：
 * 1. 秒杀券时间窗增加 5 秒本地短缓存，2,000 并发下避免每次请求重复查询 MySQL tb_seckill_voucher；
 * 2. 正常首次下单不再每次回源 MySQL 查活跃请求，也不再盲目先查一次 Redis ensureStock，
 *    仅在 Lua 返回 -1（Redis 丢失）或 -3（并发重复）时才回源 DB 兜底；
 * 3. saveQueued + bindRequest 通过 Redis Pipeline 合并为 1 次网络往返。
 */
@Slf4j
@Service
public class VoucherOrderServiceImpl extends ServiceImpl<VoucherOrderMapper, VoucherOrder>
        implements IVoucherOrderService {

    private static final long SEND_TIMEOUT_MS = 500L;
    private static final long VOUCHER_WINDOW_CACHE_TTL_MS = 5_000L;

    private final ConcurrentHashMap<Long, CachedVoucherWindow> voucherWindowCache = new ConcurrentHashMap<>();

    @Resource
    private SeckillRedisService redisService;

    @Resource
    private ISeckillVoucherService seckillVoucherService;

    @Resource
    private SeckillRequestService requestService;

    @Resource
    private SeckillCacheService cacheService;

    @Resource
    private SeckillStockService stockService;

    @Resource
    private MessageProducer producer;

    @Resource
    private SeckillMetrics metrics;

    @Override
    public SeckillSubmitResult seckillVoucher(Long voucherId, String ip) {
        UserDTO user = UserHolder.getUser();
        if (user == null) {
            return SeckillSubmitResult.rejected(401, "请先登录");
        }
        return seckillVoucher(voucherId, ip, user.getId());
    }

    @Override
    public SeckillSubmitResult seckillVoucher(Long voucherId, String ip, Long userId) {
        long startNanos = System.nanoTime();
        try {
            return doSeckillVoucher(voucherId, ip, userId);
        } finally {
            if (metrics != null) {
                metrics.recordAcceptDuration(System.nanoTime() - startNanos, TimeUnit.NANOSECONDS);
            }
        }
    }

    private SeckillSubmitResult doSeckillVoucher(Long voucherId, String ip, Long userId) {
        // 1) 限流放在最前面：未登录脚本也会消耗令牌
        if (!redisService.acquireRate(ip)) {
            metrics.recordAccept("RATE_LIMITED");
            return SeckillSubmitResult.rejected(429, "请求过于频繁，请稍后再试");
        }
        if (userId == null) {
            return SeckillSubmitResult.rejected(401, "缺少用户身份");
        }

        // 2) 时间窗（5s 本地短缓存，避免 2,000 并发全部穿透到 MySQL）
        SeckillVoucher seckillVoucher = loadVoucherWindow(voucherId);
        if (seckillVoucher == null) {
            return SeckillSubmitResult.rejected(404, "秒杀券不存在");
        }
        LocalDateTime now = LocalDateTime.now();
        if (now.isBefore(seckillVoucher.getBeginTime())) {
            return SeckillSubmitResult.rejected(200, "秒杀尚未开始");
        }
        if (now.isAfter(seckillVoucher.getEndTime())) {
            return SeckillSubmitResult.rejected(200, "秒杀已结束");
        }

        // 3) 重复点击复用：热路径仅读 Redis reqmap，不打 MySQL；Redis 丢失/并发竞争时再回源 DB
        SeckillSubmitResult existing = resolveExistingFromCache(userId, voucherId);
        if (existing != null) {
            metrics.recordAccept("REUSE");
            return existing;
        }

        // 4) Lua 原子预扣（直接尝试，仅 -1 缺失库存时才触发 ensureStock 与 DB 活跃请求兜底）
        String requestId = Ulid.next();
        int result = redisService.preDeduct(voucherId, userId);
        if (result == -1) {
            // Redis 库存缺失（首次未预热或 F8 Redis 清空）：重建库存并检查 DB 已有活跃请求
            if (stockService.ensureStock(voucherId) == null) {
                return SeckillSubmitResult.rejected(404, "秒杀券不存在");
            }
            SeckillSubmitResult dbExisting = resolveExistingFromDb(userId, voucherId);
            if (dbExisting != null) {
                metrics.recordAccept("REUSE");
                return dbExisting;
            }
            result = redisService.preDeduct(voucherId, userId);
        }
        if (result != 0) {
            if (result == -3) {
                // 并发重复：另一个线程刚刚写入 reqmap 或 DB
                SeckillSubmitResult raced = resolveExistingFromCache(userId, voucherId);
                if (raced == null) {
                    raced = resolveExistingFromDb(userId, voucherId);
                }
                if (raced != null) {
                    return raced;
                }
                return SeckillSubmitResult.rejected(200, "不能重复下单");
            }
            if (result == -1) {
                return SeckillSubmitResult.rejected(200, "库存未初始化");
            }
            if (result == -2) {
                return SeckillSubmitResult.rejected(200, "库存不足");
            }
            return SeckillSubmitResult.rejected(200, "下单失败");
        }

        // 5) 落请求记录（事实来源），再用 Redis Pipeline 一次合并写缓存与绑定 reqmap
        try {
            requestService.createQueued(requestId, userId, voucherId);
        } catch (RuntimeException e) {
            cacheService.compensateOnce("request:" + requestId, voucherId, userId);
            log.error("写入秒杀请求失败 requestId={} userId={} voucherId={}", requestId, userId, voucherId, e);
            return SeckillSubmitResult.rejected(503, "系统繁忙，请稍后重试");
        }
        try {
            cacheService.saveQueuedAndBind(requestId, userId, voucherId);
        } catch (RuntimeException e) {
            // Redis 失败不影响 DB 事实，结果查询会回源
            log.warn("写入秒杀缓存失败 requestId={}", requestId, e);
        }

        // 6) 同步发送，超时 500ms
        SeckillOrderRequestedEvent payload = new SeckillOrderRequestedEvent(requestId, userId, voucherId, ip);
        EventEnvelope<SeckillOrderRequestedEvent> event = EventEnvelope.of(
                EventType.SECKILL_ORDER_REQUESTED, "hmdp-order-service", userId, payload, TraceContext.currentTraceId());
        // eventId 复用 requestId：既唯一，又让管理端重投可以精确命中消费幂等键
        event.setEventId(requestId);
        SendOutcome outcome = producer.send(MqConstants.Topics.SECKILL_ORDER, MqConstants.Tags.CREATE,
                userId + ":" + voucherId, event, SEND_TIMEOUT_MS);

        if (outcome.isOk()) {
            metrics.recordAccept("QUEUED");
            return SeckillSubmitResult.accepted(requestId, SeckillRequestStatus.QUEUED);
        }
        if (outcome.getStatus() == SendOutcome.Status.SEND_UNKNOWN) {
            requestService.markSendingUnknown(requestId);
            cacheService.markSendingUnknown(requestId);
            metrics.recordAccept("SENDING_UNKNOWN");
            return SeckillSubmitResult.accepted(requestId, SeckillRequestStatus.SENDING_UNKNOWN);
        }

        // 明确失败：可以安全回补（消息确定未入队）
        try {
            requestService.markFailed(requestId, "SEND_FAILED");
            cacheService.markFailed(requestId, "SEND_FAILED");
        } finally {
            cacheService.unbindRequest(userId, voucherId);
            cacheService.compensateOnce("request:" + requestId, voucherId, userId);
        }
        metrics.recordAccept("SEND_FAILED");
        return SeckillSubmitResult.rejected(503, "系统繁忙，请稍后重试");
    }

    private SeckillVoucher loadVoucherWindow(Long voucherId) {
        if (voucherId == null) {
            return null;
        }
        long nowMs = System.currentTimeMillis();
        CachedVoucherWindow cached = voucherWindowCache.get(voucherId);
        if (cached != null && cached.expireAtMs > nowMs) {
            return cached.voucher;
        }
        SeckillVoucher fresh = seckillVoucherService.getById(voucherId);
        if (fresh != null) {
            if (voucherWindowCache.size() > 1024) {
                voucherWindowCache.clear();
            }
            voucherWindowCache.put(voucherId, new CachedVoucherWindow(fresh, nowMs + VOUCHER_WINDOW_CACHE_TTL_MS));
        }
        return fresh;
    }

    private SeckillSubmitResult resolveExistingFromCache(Long userId, Long voucherId) {
        String bound = cacheService.getBoundRequestId(userId, voucherId);
        if (bound == null) {
            return null;
        }
        Map<String, String> cache = cacheService.getRequest(bound);
        SeckillRequestStatus status = cache.isEmpty()
                ? null : SeckillRequestStatus.fromName(cache.get("status"));
        if (status == SeckillRequestStatus.CREATED) {
            return SeckillSubmitResult.accepted(bound, status);
        }
        if (status != null && !status.isTerminal()) {
            return SeckillSubmitResult.accepted(bound, status);
        }
        if (status == SeckillRequestStatus.FAILED || status == SeckillRequestStatus.CANCELLED) {
            cacheService.unbindRequest(userId, voucherId);
        }
        return null;
    }

    private SeckillSubmitResult resolveExistingFromDb(Long userId, Long voucherId) {
        SeckillRequest active = requestService.findLatestActive(userId, voucherId);
        if (active != null) {
            SeckillRequestStatus status = SeckillRequestStatus.fromDb(active.getStatus());
            cacheService.backfill(active);
            cacheService.bindRequest(userId, voucherId, active.getRequestId());
            return SeckillSubmitResult.accepted(active.getRequestId(), status);
        }
        return null;
    }

    private static final class CachedVoucherWindow {
        private final SeckillVoucher voucher;
        private final long expireAtMs;

        private CachedVoucherWindow(SeckillVoucher voucher, long expireAtMs) {
            this.voucher = voucher;
            this.expireAtMs = expireAtMs;
        }
    }
}
