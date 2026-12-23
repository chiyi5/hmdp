package com.hmdp.mq.support;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.time.Duration;
import java.util.Collections;
import java.util.UUID;

/**
 * 基于 Redis SETNX + Lua 比较删除的轻量互斥锁。
 * 用于 outbox 定时投递、对账等“多实例只能有一个执行”的场景。
 */
@Component
public class RedisMutex {

    private static final DefaultRedisScript<Long> UNLOCK_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class);

    private static final DefaultRedisScript<Long> RENEW_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('expire', KEYS[1], ARGV[2]) else return 0 end",
            Long.class);

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    public String tryLock(String key, Duration ttl) {
        String token = UUID.randomUUID().toString();
        Boolean success = stringRedisTemplate.opsForValue().setIfAbsent(key, token, ttl);
        return Boolean.TRUE.equals(success) ? token : null;
    }

    public void unlock(String key, String token) {
        if (token == null) {
            return;
        }
        stringRedisTemplate.execute(UNLOCK_SCRIPT, Collections.singletonList(key), token);
    }

    /**
     * 续租：只有持有同一 token 才延长 TTL。
     * 返回 false 表示锁已丢失，调用方应立即停止本轮任务。
     */
    public boolean renew(String key, String token, Duration ttl) {
        if (token == null) {
            return false;
        }
        Long result = stringRedisTemplate.execute(RENEW_SCRIPT, Collections.singletonList(key),
                token, String.valueOf(ttl.getSeconds()));
        return result != null && result == 1L;
    }
}
