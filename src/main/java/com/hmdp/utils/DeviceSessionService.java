package com.hmdp.utils;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.util.concurrent.TimeUnit;

import static com.hmdp.utils.RedisConstants.*;

/**
 * 登录设备会话管理：支持同一账号最多 3 台设备同时在线的约束，
 * 以及 JWT 黑名单主动失效。
 */
@Component
public class DeviceSessionService {

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    /** 同一账号最多同时在线设备数 */
    public static final long MAX_ONLINE_DEVICES = 3;

    /**
     * 登记一个已登录设备，使该设备保持在线。
     * 若在线设备数超过上限，则踢掉最早活动的设备。
     */
    public void registerDevice(String userId, String deviceId) {
        String key = LOGIN_DEVICE_KEY + userId;
        stringRedisTemplate.opsForZSet().add(key, deviceId, System.currentTimeMillis());
        Long size = stringRedisTemplate.opsForZSet().zCard(key);
        if (size != null && size > MAX_ONLINE_DEVICES) {
            // 移除最旧的设备（rank 0 为最早）
            stringRedisTemplate.opsForZSet().removeRange(key, 0, size - MAX_ONLINE_DEVICES - 1);
        }
        stringRedisTemplate.expire(key, LOGIN_DEVICE_TTL, TimeUnit.SECONDS);
    }

    /** 设备是否仍在线（登录时登记过，且未被踢下线）。 */
    public boolean isDeviceActive(String userId, String deviceId) {
        Double score = stringRedisTemplate.opsForZSet().score(LOGIN_DEVICE_KEY + userId, deviceId);
        return score != null;
    }

    /** 更新设备活跃时间（静默续期时调用）。 */
    public void touch(String userId, String deviceId) {
        stringRedisTemplate.opsForZSet().add(LOGIN_DEVICE_KEY + userId, deviceId, System.currentTimeMillis());
        stringRedisTemplate.expire(LOGIN_DEVICE_KEY + userId, LOGIN_DEVICE_TTL, TimeUnit.SECONDS);
    }

    /** 设备的 refresh token 刷新时，同时给 access token 黑名单腾出空间（简化：直接更新活跃时间）。 */
    public void refreshToken(String userId, String deviceId) {
        touch(userId, deviceId);
    }

    /** 登出：移除设备在线记录。 */
    public void removeDevice(String userId, String deviceId) {
        stringRedisTemplate.opsForZSet().remove(LOGIN_DEVICE_KEY + userId, deviceId);
    }

    /** 将某个 jti 加入黑名单，TTL 为 token 剩余存活时间。 */
    public void blacklist(String jti, long ttlSeconds) {
        if (jti == null || ttlSeconds <= 0) {
            return;
        }
        stringRedisTemplate.opsForValue().set(LOGIN_BLACKLIST_KEY + jti, "1", ttlSeconds, TimeUnit.SECONDS);
    }

    /** 判断某个 jti 是否已进入黑名单。 */
    public boolean isBlacklisted(String jti) {
        if (jti == null) {
            return false;
        }
        return Boolean.TRUE.equals(stringRedisTemplate.hasKey(LOGIN_BLACKLIST_KEY + jti));
    }
}
