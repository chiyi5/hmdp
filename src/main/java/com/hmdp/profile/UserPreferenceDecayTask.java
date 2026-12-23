package com.hmdp.profile;

import com.hmdp.mq.support.RedisMutex;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.time.Duration;
import java.time.LocalDateTime;

/**
 * 每日画像衰减任务（M6-03）：半衰期 30 天，清理低权重标签。
 * 多实例下通过 RedisMutex 保证同一时间只有一个实例执行。
 */
@Slf4j
@Component
public class UserPreferenceDecayTask {

    private static final String LOCK_KEY = "lock:profile:decay";

    @Resource
    private UserPreferenceService preferenceService;

    @Resource
    private RedisMutex redisMutex;

    @Value("${hmdp.profile.decay-enabled:true}")
    private boolean enabled;

    @Scheduled(cron = "${hmdp.profile.decay-cron:0 0 3 * * ?}")
    public void run() {
        if (!enabled) {
            return;
        }
        String token = redisMutex.tryLock(LOCK_KEY, Duration.ofMinutes(10));
        if (token == null) {
            return;
        }
        try {
            UserPreferenceService.DecaySummary summary = preferenceService.decayAll(LocalDateTime.now());
            log.info("用户画像衰减完成 scanned={} updated={} removed={} affectedUsers={}",
                    summary.getScanned(), summary.getUpdated(), summary.getRemoved(), summary.getAffectedUsers());
        } finally {
            redisMutex.unlock(LOCK_KEY, token);
        }
    }
}
