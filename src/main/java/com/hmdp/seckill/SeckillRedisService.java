package com.hmdp.seckill;

import cn.hutool.core.io.resource.ResourceUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;

import javax.annotation.PostConstruct;
import javax.annotation.Resource;
import java.util.Arrays;
import java.util.Collections;

import static com.hmdp.utils.RedisConstants.SECKILL_RATE_LIMIT_KEY;
import static com.hmdp.utils.RedisConstants.SECKILL_STOCK_KEY;
import static com.hmdp.utils.RedisConstants.SECKILL_USER_KEY;

/** 秒杀 Redis 原子操作：限流与预扣。抽出来便于单测与复用。 */
@Slf4j
@Service
public class SeckillRedisService {

    @Value("${hmdp.seckill.rate-limit-per-second:2}")
    private long rateLimit;

    @Value("${hmdp.seckill.rate-capacity:2}")
    private long rateCapacity;

    @PostConstruct
    public void logRateConfig() {
        log.info("秒杀限流配置：limit={}/s capacity={}", rateLimit, rateCapacity);
    }

    private static final RedisScript<Long> SECKILL_SCRIPT = new DefaultRedisScript<>(
            ResourceUtil.readUtf8Str("lua/seckill.lua"), Long.class);
    private static final RedisScript<Long> RATE_LIMIT_SCRIPT = new DefaultRedisScript<>(
            ResourceUtil.readUtf8Str("lua/rate_limit.lua"), Long.class);

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    public boolean acquireRate(String ip) {
        Long allowed = stringRedisTemplate.execute(
                RATE_LIMIT_SCRIPT,
                Collections.singletonList(SECKILL_RATE_LIMIT_KEY + ip),
                String.valueOf(rateLimit),
                String.valueOf(rateCapacity),
                String.valueOf(System.currentTimeMillis()));
        return allowed != null && allowed == 1L;
    }

    /**
     * @return 0 成功；-1 库存未初始化；-2 库存不足；-3 重复下单
     */
    public int preDeduct(Long voucherId, Long userId) {
        Long result = stringRedisTemplate.execute(
                SECKILL_SCRIPT,
                Arrays.asList(SECKILL_STOCK_KEY + voucherId, SECKILL_USER_KEY + voucherId),
                String.valueOf(userId));
        return result == null ? -1 : result.intValue();
    }
}
