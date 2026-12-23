package com.hmdp.internal.audit;

import com.hmdp.mq.support.RedisMutex;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.time.Duration;

/**
 * 审计保留策略（M6-09）：每日清理超过 90 天的工具与写操作审计记录。
 */
@Slf4j
@Component
public class AuditRetentionTask {

    private static final String LOCK_KEY = "lock:audit:retention";

    @Resource
    private AgentAuditService auditService;

    @Resource
    private RedisMutex redisMutex;

    @Value("${hmdp.audit.retention-days:90}")
    private int retentionDays;

    @Scheduled(cron = "${hmdp.audit.retention-cron:0 30 3 * * ?}")
    public void run() {
        String token = redisMutex.tryLock(LOCK_KEY, Duration.ofMinutes(10));
        if (token == null) {
            return;
        }
        try {
            int purged = auditService.purgeOlderThanDays(retentionDays);
            if (purged > 0) {
                log.info("清理过期审计记录 retentionDays={} removed={}", retentionDays, purged);
            }
        } finally {
            redisMutex.unlock(LOCK_KEY, token);
        }
    }
}
