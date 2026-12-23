package com.hmdp.task;

import com.hmdp.entity.SeckillRequest;
import com.hmdp.entity.VoucherOrder;
import com.hmdp.mapper.VoucherOrderMapper;
import com.hmdp.mq.support.RedisMutex;
import com.hmdp.seckill.SeckillCacheService;
import com.hmdp.seckill.SeckillMetrics;
import com.hmdp.seckill.SeckillRequestService;
import com.hmdp.seckill.SeckillRequestStatus;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

import static com.hmdp.utils.RedisConstants.LOCK_SECKILL_SEND_CHECK;

/**
 * 发送未知核查 + QUEUED 兜底（M2-08）。
 *
 * 1) SENDING_UNKNOWN 超过 10 秒：查到订单 → CREATED；查不到 → FAILED + 回补；
 * 2) QUEUED 超过 2 分钟仍无订单：消费链路可能已经进死信，置 FAILED + 回补。
 *
 * 两步都先做 SQL CAS，确保同一请求只收尾一次。
 */
@Slf4j
@Component
public class SeckillSendCheckTask {

    @Value("${hmdp.seckill.send-check-batch:200}")
    private int batchSize;

    @Value("${hmdp.seckill.unknown-timeout-seconds:10}")
    private long unknownTimeoutSeconds;

    @Value("${hmdp.seckill.queued-timeout-minutes:2}")
    private long queuedTimeoutMinutes;

    @Resource
    private SeckillRequestService requestService;

    @Resource
    private VoucherOrderMapper voucherOrderMapper;

    @Resource
    private SeckillCacheService cacheService;

    @Resource
    private RedisMutex redisMutex;

    @Resource
    private SeckillMetrics metrics;

    @Scheduled(fixedDelayString = "${hmdp.seckill.send-check-interval-ms:10000}",
            initialDelayString = "${hmdp.seckill.send-check-initial-delay-ms:15000}")
    public void check() {
        String token = redisMutex.tryLock(LOCK_SECKILL_SEND_CHECK, Duration.ofSeconds(60));
        if (token == null) {
            return;
        }
        try {
            checkSendingUnknown();
            checkStaleQueued();
        } catch (Exception e) {
            log.error("秒杀发送核查任务异常", e);
        } finally {
            redisMutex.unlock(LOCK_SECKILL_SEND_CHECK, token);
        }
    }

    private void checkSendingUnknown() {
        LocalDateTime before = LocalDateTime.now().minusSeconds(unknownTimeoutSeconds);
        List<SeckillRequest> requests = requestService.findStale(
                SeckillRequestStatus.SENDING_UNKNOWN, before, batchSize);
        for (SeckillRequest request : requests) {
            VoucherOrder order = voucherOrderMapper.findByRequestId(request.getRequestId());
            if (order != null) {
                if (requestService.markCreated(request.getRequestId(), order.getId())) {
                    cacheService.markCreated(request.getRequestId(), order.getId());
                    metrics.recordAccept("UNKNOWN_RESOLVED_CREATED");
                }
                continue;
            }
            if (requestService.markFailed(request.getRequestId(), "SEND_UNKNOWN_TIMEOUT")) {
                cacheService.markFailed(request.getRequestId(), "SEND_UNKNOWN_TIMEOUT");
                cacheService.compensateOnce("request:" + request.getRequestId(),
                        request.getVoucherId(), request.getUserId());
                cacheService.unbindRequest(request.getUserId(), request.getVoucherId());
                metrics.recordAccept("UNKNOWN_RESOLVED_FAILED");
                log.warn("发送未知核查判定失败 requestId={} voucherId={}",
                        request.getRequestId(), request.getVoucherId());
            }
        }
    }

    private void checkStaleQueued() {
        LocalDateTime before = LocalDateTime.now().minusMinutes(queuedTimeoutMinutes);
        List<SeckillRequest> requests = requestService.findStale(
                SeckillRequestStatus.QUEUED, before, batchSize);
        for (SeckillRequest request : requests) {
            VoucherOrder order = voucherOrderMapper.findByRequestId(request.getRequestId());
            if (order != null) {
                if (requestService.markCreated(request.getRequestId(), order.getId())) {
                    cacheService.markCreated(request.getRequestId(), order.getId());
                }
                continue;
            }
            if (requestService.markFailed(request.getRequestId(), "CONSUME_TIMEOUT")) {
                cacheService.markFailed(request.getRequestId(), "CONSUME_TIMEOUT");
                cacheService.compensateOnce("request:" + request.getRequestId(),
                        request.getVoucherId(), request.getUserId());
                cacheService.unbindRequest(request.getUserId(), request.getVoucherId());
                metrics.recordAccept("QUEUED_TIMEOUT_FAILED");
                log.warn("QUEUED 超时未落单，置失败并回补 requestId={} voucherId={}",
                        request.getRequestId(), request.getVoucherId());
            }
        }
    }
}
