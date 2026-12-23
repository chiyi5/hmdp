package com.hmdp.internal.write;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmdp.internal.api.InternalApiException;
import com.hmdp.internal.api.InternalErrorCode;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * 写工具幂等映射（M3-06）。
 *
 * key = agent:idem:{tool}:{userId}:{idempotencyKey}
 * 值 = PROCESSING 短锁 → 最终响应 JSON（TTL 24h）。
 *
 * Redis 只做“同一 actionId 返回同一结果”的加速与去重；
 * 真正的正确性仍由数据库唯一键（领券）与请求状态机（秒杀）兜底。
 */
@Slf4j
@Service
public class AgentIdempotencyService {

    private static final String PREFIX = "agent:idem:";
    private static final String PROCESSING = "{\"state\":\"PROCESSING\"}";

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Resource
    private ObjectMapper objectMapper;

    @Value("${hmdp.agent.idempotency.ttl-seconds:86400}")
    private long ttlSeconds;

    @Value("${hmdp.agent.idempotency.lock-ttl-seconds:60}")
    private long lockTtlSeconds;

    public Optional<StoredResponse> find(String tool, Long userId, String key) {
        String value;
        try {
            value = stringRedisTemplate.opsForValue().get(redisKey(tool, userId, key));
        } catch (RuntimeException e) {
            throw unavailable(e);
        }
        if (value == null) {
            return Optional.empty();
        }
        if (PROCESSING.equals(value)) {
            throw new InternalApiException(InternalErrorCode.ACTION_CONFLICT,
                    "同一幂等键的请求正在处理中");
        }
        try {
            return Optional.of(objectMapper.readValue(value, StoredResponse.class));
        } catch (Exception e) {
            log.warn("幂等记录解析失败 tool={} userId={} key={}", tool, userId, key, e);
            throw new InternalApiException(InternalErrorCode.ACTION_CONFLICT,
                    "幂等记录状态异常，请换一个幂等键或稍后重试");
        }
    }

    /** 抢占执行权；false 表示另一个请求正在处理同一个 key。 */
    public boolean lock(String tool, Long userId, String key) {
        try {
            Boolean acquired = stringRedisTemplate.opsForValue()
                    .setIfAbsent(redisKey(tool, userId, key), PROCESSING, lockTtlSeconds, TimeUnit.SECONDS);
            return Boolean.TRUE.equals(acquired);
        } catch (RuntimeException e) {
            throw unavailable(e);
        }
    }

    public void complete(String tool, Long userId, String key, StoredResponse response) {
        try {
            stringRedisTemplate.opsForValue().set(redisKey(tool, userId, key),
                    objectMapper.writeValueAsString(response), ttlSeconds, TimeUnit.SECONDS);
        } catch (RuntimeException e) {
            throw unavailable(e);
        } catch (Exception e) {
            throw new InternalApiException(InternalErrorCode.INTERNAL_ERROR, "幂等结果序列化失败");
        }
    }

    public void release(String tool, Long userId, String key) {
        try {
            stringRedisTemplate.delete(redisKey(tool, userId, key));
        } catch (RuntimeException e) {
            log.warn("释放幂等锁失败 tool={} userId={} key={}", tool, userId, key, e);
        }
    }

    private String redisKey(String tool, Long userId, String key) {
        return PREFIX + tool + ":" + userId + ":" + key;
    }

    private InternalApiException unavailable(RuntimeException e) {
        log.error("幂等存储不可用", e);
        return new InternalApiException(InternalErrorCode.AGENT_UNAVAILABLE,
                "幂等存储不可用，写操作已拒绝");
    }

    /** 可回放的响应快照。data 用 Object，反序列化后按 Jackson Map/List 原样返回。 */
    @Data
    public static class StoredResponse {
        private int httpStatus;
        private String code;
        private String message;
        private Object data;

        public StoredResponse() {
        }

        public StoredResponse(int httpStatus, String code, String message, Object data) {
            this.httpStatus = httpStatus;
            this.code = code;
            this.message = message;
            this.data = data;
        }
    }
}
