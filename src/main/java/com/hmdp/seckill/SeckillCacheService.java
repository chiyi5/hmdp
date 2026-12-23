package com.hmdp.seckill;

import cn.hutool.core.io.resource.ResourceUtil;
import com.hmdp.entity.SeckillRequest;
import org.springframework.data.redis.connection.StringRedisConnection;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static com.hmdp.utils.RedisConstants.SECKILL_COMPENSATED_KEY;
import static com.hmdp.utils.RedisConstants.SECKILL_REQMAP_KEY;
import static com.hmdp.utils.RedisConstants.SECKILL_REQMAP_TTL_MINUTES;
import static com.hmdp.utils.RedisConstants.SECKILL_REQUEST_KEY;
import static com.hmdp.utils.RedisConstants.SECKILL_REQUEST_TTL_MINUTES;
import static com.hmdp.utils.RedisConstants.SECKILL_STOCK_KEY;
import static com.hmdp.utils.RedisConstants.SECKILL_USER_KEY;

/**
 * 秒杀 Redis 缓存与补偿（M2）。
 *
 * 约定：
 * - seckill:request:{requestId} 是结果缓存，不是唯一事实来源；
 * - seckill:reqmap:{userId}:{voucherId} 用于重复点击复用 requestId；
 * - 所有库存回补都先抢 seckill:compensated:{scope} 标记，避免发送失败、核查、超时、对账多路径重复 INCR。
 */
@Service
public class SeckillCacheService {

    private static final String F_STATUS = "status";
    private static final String F_ORDER_ID = "orderId";
    private static final String F_REASON = "reason";
    private static final String F_USER_ID = "userId";
    private static final String F_VOUCHER_ID = "voucherId";

    private static final RedisScript<Long> COMPENSATE_SCRIPT = new DefaultRedisScript<>(
            ResourceUtil.readUtf8Str("lua/seckill_compensate.lua"), Long.class);
    private static final RedisScript<Long> REFUND_DUPLICATE_SCRIPT = new DefaultRedisScript<>(
            "if (redis.call('exists', KEYS[1]) == 1) then redis.call('incr', KEYS[1]) end "
                    + "redis.call('sadd', KEYS[2], ARGV[1]) return 1",
            Long.class);
    private static final RedisScript<Long> RECONCILE_SCRIPT = new DefaultRedisScript<>(
            ResourceUtil.readUtf8Str("lua/seckill_reconcile.lua"), Long.class);

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    public void saveQueued(String requestId, Long userId, Long voucherId) {
        Map<String, String> fields = new HashMap<>();
        fields.put(F_STATUS, SeckillRequestStatus.QUEUED.name());
        fields.put(F_USER_ID, String.valueOf(userId));
        fields.put(F_VOUCHER_ID, String.valueOf(voucherId));
        String key = requestKey(requestId);
        stringRedisTemplate.opsForHash().putAll(key, fields);
        stringRedisTemplate.expire(key, SECKILL_REQUEST_TTL_MINUTES, TimeUnit.MINUTES);
    }

    /**
     * M7-07：用 Redis Pipeline 将 saveQueued(HMSET + EXPIRE) 与 bindRequest(SETEX) 合并为 1 次网络往返，
     * 降低高并发秒杀接单路径的 Redis RTT 与连接占用。
     */
    public void saveQueuedAndBind(String requestId, Long userId, Long voucherId) {
        String reqKey = requestKey(requestId);
        String mapKey = reqMapKey(userId, voucherId);
        long reqTtlSeconds = TimeUnit.MINUTES.toSeconds(SECKILL_REQUEST_TTL_MINUTES);
        long mapTtlSeconds = TimeUnit.MINUTES.toSeconds(SECKILL_REQMAP_TTL_MINUTES);
        Map<String, String> fields = new HashMap<>(4);
        fields.put(F_STATUS, SeckillRequestStatus.QUEUED.name());
        fields.put(F_USER_ID, String.valueOf(userId));
        fields.put(F_VOUCHER_ID, String.valueOf(voucherId));
        stringRedisTemplate.executePipelined((RedisCallback<Object>) connection -> {
            StringRedisConnection strConn = (StringRedisConnection) connection;
            strConn.hMSet(reqKey, fields);
            strConn.expire(reqKey, reqTtlSeconds);
            strConn.setEx(mapKey, mapTtlSeconds, requestId);
            return null;
        });
    }

    public void markSendingUnknown(String requestId) {
        updateStatus(requestId, SeckillRequestStatus.SENDING_UNKNOWN, null, null);
    }

    public void markCreated(String requestId, Long orderId) {
        updateStatus(requestId, SeckillRequestStatus.CREATED, orderId, null);
    }

    public void markFailed(String requestId, String reason) {
        updateStatus(requestId, SeckillRequestStatus.FAILED, null, reason);
    }

    public void markCancelled(String requestId, String reason) {
        updateStatus(requestId, SeckillRequestStatus.CANCELLED, null, reason);
    }

    private void updateStatus(String requestId, SeckillRequestStatus status, Long orderId, String reason) {
        String key = requestKey(requestId);
        Map<String, String> fields = new HashMap<>();
        fields.put(F_STATUS, status.name());
        if (orderId != null) {
            fields.put(F_ORDER_ID, String.valueOf(orderId));
        }
        if (reason != null) {
            fields.put(F_REASON, reason);
        }
        stringRedisTemplate.opsForHash().putAll(key, fields);
        stringRedisTemplate.expire(key, SECKILL_REQUEST_TTL_MINUTES, TimeUnit.MINUTES);
    }

    public void backfill(SeckillRequest request) {
        String key = requestKey(request.getRequestId());
        Map<String, String> fields = new HashMap<>();
        fields.put(F_STATUS, SeckillRequestStatus.fromDb(request.getStatus()).name());
        fields.put(F_USER_ID, String.valueOf(request.getUserId()));
        fields.put(F_VOUCHER_ID, String.valueOf(request.getVoucherId()));
        if (request.getOrderId() != null) {
            fields.put(F_ORDER_ID, String.valueOf(request.getOrderId()));
        }
        if (request.getReason() != null) {
            fields.put(F_REASON, request.getReason());
        }
        stringRedisTemplate.opsForHash().putAll(key, fields);
        stringRedisTemplate.expire(key, SECKILL_REQUEST_TTL_MINUTES, TimeUnit.MINUTES);
    }

    public Map<String, String> getRequest(String requestId) {
        Map<Object, Object> raw = stringRedisTemplate.opsForHash().entries(requestKey(requestId));
        Map<String, String> result = new HashMap<>();
        for (Map.Entry<Object, Object> entry : raw.entrySet()) {
            result.put(String.valueOf(entry.getKey()), String.valueOf(entry.getValue()));
        }
        return result;
    }

    public void deleteRequest(String requestId) {
        stringRedisTemplate.delete(requestKey(requestId));
    }

    public void bindRequest(Long userId, Long voucherId, String requestId) {
        stringRedisTemplate.opsForValue().set(reqMapKey(userId, voucherId), requestId,
                SECKILL_REQMAP_TTL_MINUTES, TimeUnit.MINUTES);
    }

    public String getBoundRequestId(Long userId, Long voucherId) {
        return stringRedisTemplate.opsForValue().get(reqMapKey(userId, voucherId));
    }

    public void unbindRequest(Long userId, Long voucherId) {
        stringRedisTemplate.delete(reqMapKey(userId, voucherId));
    }

    /**
     * 补偿一次库存（失败/取消场景：回补库存并移除一人一单去重标记）。
     *
     * @param scope 幂等范围：request:{requestId} 或 order:{orderId}
     * @return true 表示本次真的执行了回补
     */
    public boolean compensateOnce(String scope, Long voucherId, Long userId) {
        Boolean first = stringRedisTemplate.opsForValue().setIfAbsent(
                SECKILL_COMPENSATED_KEY + scope, "1", 1, TimeUnit.HOURS);
        if (!Boolean.TRUE.equals(first)) {
            return false;
        }
        stringRedisTemplate.execute(COMPENSATE_SCRIPT,
                Arrays.asList(SECKILL_STOCK_KEY + voucherId, SECKILL_USER_KEY + voucherId),
                String.valueOf(userId));
        return true;
    }

    /**
     * 已购用户重复预扣退回：仅当库存 key 存在时退还 +1 Redis 库存，同时保留/补齐一人一单去重标记（SADD），
     * 防止 Redis 去重集合丢失后老买家重入造成库存少卖泄漏。
     */
    public boolean refundDuplicateOnce(String scope, Long voucherId, Long userId) {
        Boolean first = stringRedisTemplate.opsForValue().setIfAbsent(
                SECKILL_COMPENSATED_KEY + scope, "1", 1, TimeUnit.HOURS);
        if (!Boolean.TRUE.equals(first)) {
            return false;
        }
        stringRedisTemplate.execute(REFUND_DUPLICATE_SCRIPT,
                Arrays.asList(SECKILL_STOCK_KEY + voucherId, SECKILL_USER_KEY + voucherId),
                String.valueOf(userId));
        return true;
    }

    public Integer getStock(Long voucherId) {
        String value = stringRedisTemplate.opsForValue().get(SECKILL_STOCK_KEY + voucherId);
        return value == null ? null : Integer.valueOf(value);
    }

    /**
     * 对账专用：库存仍等于 expected 时才增加 delta，比较与增加在 Lua 中原子完成。
     *
     * @return true 表示已补；false 表示库存已变化，本次未补
     */
    public boolean incrStockIfUnchanged(Long voucherId, int expected, int delta) {
        Long result = stringRedisTemplate.execute(RECONCILE_SCRIPT,
                Collections.singletonList(SECKILL_STOCK_KEY + voucherId),
                String.valueOf(expected), String.valueOf(delta));
        return result != null && result == 1L;
    }

    private String requestKey(String requestId) {
        return SECKILL_REQUEST_KEY + requestId;
    }

    private String reqMapKey(Long userId, Long voucherId) {
        return SECKILL_REQMAP_KEY + userId + ":" + voucherId;
    }
}
