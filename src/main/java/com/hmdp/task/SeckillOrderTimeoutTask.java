package com.hmdp.task;

import com.hmdp.entity.VoucherOrder;
import com.hmdp.mapper.VoucherOrderMapper;
import com.hmdp.mq.support.RedisMutex;
import com.hmdp.seckill.SeckillCancelService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

import static com.hmdp.utils.RedisConstants.LOCK_ORDER_TIMEOUT;

/**
 * 超时取消兜底（M2-09）。
 *
 * 主链路是 5 分钟延迟消息；本任务只处理“延迟消息丢失”的漏网订单。
 * 不重复实现补偿逻辑，统一调用 SeckillCancelService.cancelOrder 的 CAS。
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "hmdp.seckill.timeout-task.enabled", havingValue = "true", matchIfMissing = true)
public class SeckillOrderTimeoutTask {

    @Value("${hmdp.seckill.pay-timeout-minutes:5}")
    private long payTimeoutMinutes;

    @Value("${hmdp.seckill.timeout-scan-batch:500}")
    private int batchSize;

    @Value("${hmdp.seckill.timeout-scan-interval-ms:300000}")
    private long scanIntervalMs;

    @Resource
    private VoucherOrderMapper orderMapper;

    @Resource
    private SeckillCancelService cancelService;

    @Resource
    private RedisMutex redisMutex;

    @Scheduled(fixedDelayString = "${hmdp.seckill.timeout-scan-interval-ms:300000}",
            initialDelayString = "${hmdp.seckill.timeout-scan-initial-delay-ms:60000}")
    public void compensateTimeoutOrders() {
        String token = redisMutex.tryLock(LOCK_ORDER_TIMEOUT, Duration.ofSeconds(120));
        if (token == null) {
            return;
        }
        try {
            LocalDateTime cutoff = LocalDateTime.now().minusMinutes(payTimeoutMinutes);
            List<VoucherOrder> orders = orderMapper.findTimeoutOrders(cutoff, batchSize);
            int cancelled = 0;
            for (VoucherOrder order : orders) {
                try {
                    if (cancelService.cancelOrder(order.getId(), "SCAN_TIMEOUT")) {
                        cancelled++;
                    }
                } catch (Exception e) {
                    log.error("兜底取消订单失败 orderId={}", order.getId(), e);
                }
            }
            if (!orders.isEmpty()) {
                log.info("超时兜底扫描：候选={} 实际取消={}", orders.size(), cancelled);
            }
        } finally {
            redisMutex.unlock(LOCK_ORDER_TIMEOUT, token);
        }
    }

    /** 暴露给测试/排查，便于确认扫描间隔配置生效。 */
    long scanIntervalMs() {
        return scanIntervalMs;
    }
}
