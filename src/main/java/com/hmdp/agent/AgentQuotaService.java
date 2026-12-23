package com.hmdp.agent;

import com.hmdp.mq.event.Ulid;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Agent 配额与限流组件（M6-08，设计文档 4.10 / 附录 A）。
 *
 * 三道闸门：
 * 1. 用户级频率限制：默认 20 条/分钟（agent:chat:rate:{userId}:{minute}）；
 * 2. 每日 token 配额：默认 200,000/天，按自然日 key 自动重置（agent:quota:{userId}:{yyyyMMdd}）；
 * 3. 单会话并发 1：基于 Redis NX 锁 + Lua 比较删除释放（agent:session:lock:{sessionId}）。
 *
 * fail-closed 策略：写操作恢复（/agent/chat/resume）在 Redis 不可用时必须拒绝，
 * 避免配额与确认态失效后产生未控副作用；普通读对话在 Redis 故障时记录告警后放行。
 */
@Slf4j
@Service
public class AgentQuotaService {

    private static final DateTimeFormatter DAY_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final RedisScript<Long> UNLOCK_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class);

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Value("${agent.rate-limit-per-minute:20}")
    private int rateLimitPerMinute = 20;

    @Value("${agent.daily-token-quota:200000}")
    private long dailyTokenQuota = 200_000L;

    @Value("${agent.session-lock-ttl-seconds:120}")
    private long sessionLockTtlSeconds = 120L;

    /**
     * 执行请求前校验：频率 + 每日配额。
     *
     * @param failClosed true 时 Redis 故障直接抛 503（写操作必选）
     */
    public void checkRateAndQuota(Long userId, boolean failClosed) {
        enforceRateLimit(userId, failClosed);
        enforceDailyQuota(userId, failClosed);
    }

    public void enforceRateLimit(Long userId, boolean failClosed) {
        long minute = System.currentTimeMillis() / 60_000L;
        String key = "agent:chat:rate:" + userId + ":" + minute;
        try {
            Long count = stringRedisTemplate.opsForValue().increment(key);
            if (count != null && count == 1L) {
                stringRedisTemplate.expire(key, 70, TimeUnit.SECONDS);
            }
            if (count != null && count > rateLimitPerMinute) {
                throw new AgentRateLimitException("请求过于频繁，每分钟最多 " + rateLimitPerMinute + " 次，请稍后再试");
            }
        } catch (AgentRateLimitException e) {
            throw e;
        } catch (RuntimeException e) {
            if (failClosed) {
                log.error("写操作限流校验失败（fail-closed 拒绝）userId={}", userId, e);
                throw new AgentUnavailableException("配额服务暂不可用，已拒绝写操作以保障安全");
            }
            log.warn("对话限流不可用，降级放行 userId={}", userId, e);
        }
    }

    public void enforceDailyQuota(Long userId, boolean failClosed) {
        String key = quotaKey(userId, LocalDate.now());
        try {
            String raw = stringRedisTemplate.opsForValue().get(key);
            long used = parseLong(raw);
            if (used >= dailyTokenQuota) {
                throw new AgentQuotaExceededException("今日 token 配额（" + dailyTokenQuota + "）已用尽，请明天再试");
            }
        } catch (AgentQuotaExceededException e) {
            throw e;
        } catch (RuntimeException e) {
            if (failClosed) {
                log.error("写操作配额校验失败（fail-closed 拒绝）userId={}", userId, e);
                throw new AgentUnavailableException("配额服务暂不可用，已拒绝写操作以保障安全");
            }
            log.warn("每日配额读取不可用，降级放行 userId={}", userId, e);
        }
    }

    /** 抢占单会话并发锁（并发=1）；返回锁 token，释放时必须传回同一 token。 */
    public String acquireSessionLock(String sessionId, boolean failClosed) {
        if (sessionId == null || sessionId.isEmpty()) {
            return null;
        }
        String key = sessionLockKey(sessionId);
        String token = Ulid.next();
        try {
            Boolean locked = stringRedisTemplate.opsForValue()
                    .setIfAbsent(key, token, sessionLockTtlSeconds, TimeUnit.SECONDS);
            if (Boolean.TRUE.equals(locked)) {
                return token;
            }
            throw new AgentRateLimitException("当前会话正在处理上一条请求，请稍候");
        } catch (AgentRateLimitException e) {
            throw e;
        } catch (RuntimeException e) {
            if (failClosed) {
                log.error("写操作会话并发锁不可用（fail-closed 拒绝）sessionId={}", sessionId, e);
                throw new AgentUnavailableException("会话锁服务不可用，已拒绝写操作");
            }
            log.warn("会话并发锁不可用，降级放行 sessionId={}", sessionId, e);
            return null;
        }
    }

    public void releaseSessionLock(String sessionId, String token) {
        if (sessionId == null || token == null) {
            return;
        }
        try {
            stringRedisTemplate.execute(UNLOCK_SCRIPT, Collections.singletonList(sessionLockKey(sessionId)), token);
        } catch (RuntimeException e) {
            log.debug("释放会话锁失败 sessionId={}", sessionId, e);
        }
    }

    public void forceDeleteSessionLock(String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) {
            return;
        }
        try {
            stringRedisTemplate.delete(sessionLockKey(sessionId));
        } catch (RuntimeException ignored) {
            // 清理失败由 TTL 兜底
        }
    }

    /** 累加用户当日已消耗 token；按自然日 key 存储并设置 26 小时 TTL。 */
    public void recordTokenUsage(Long userId, int inputTokens, int outputTokens) {
        long delta = Math.max(0L, (long) inputTokens + (long) outputTokens);
        if (userId == null || delta <= 0) {
            return;
        }
        String key = quotaKey(userId, LocalDate.now());
        try {
            Long total = stringRedisTemplate.opsForValue().increment(key, delta);
            if (total != null && total == delta) {
                stringRedisTemplate.expire(key, 26, TimeUnit.HOURS);
            }
        } catch (RuntimeException e) {
            log.debug("记录 token 配额失败 userId={} delta={}", userId, delta, e);
        }
    }

    public Map<String, Object> quotaStatus(Long userId) {
        long used = 0L;
        try {
            used = parseLong(stringRedisTemplate.opsForValue().get(quotaKey(userId, LocalDate.now())));
        } catch (RuntimeException e) {
            log.debug("读取配额状态失败 userId={}", userId, e);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("date", LocalDate.now().format(DAY_FMT));
        data.put("dailyTokenQuota", dailyTokenQuota);
        data.put("dailyTokenUsed", used);
        data.put("dailyTokenRemaining", Math.max(0L, dailyTokenQuota - used));
        data.put("rateLimitPerMinute", rateLimitPerMinute);
        return data;
    }

    public static String quotaKey(Long userId, LocalDate date) {
        return "agent:quota:" + userId + ":" + date.format(DAY_FMT);
    }

    public static String sessionLockKey(String sessionId) {
        return "agent:session:lock:" + sessionId;
    }

    private long parseLong(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return 0L;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }
}
