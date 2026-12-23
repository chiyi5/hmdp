package com.hmdp.service.impl;

import com.hmdp.dto.Result;
import com.hmdp.service.IStatsService;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static com.hmdp.utils.RedisConstants.PAGE_DAU_KEY;
import static com.hmdp.utils.RedisConstants.PAGE_UV_KEY;

/**
 * 数据统计：
 * UV 用 HyperLogLog（误差 < 1%，内存极小），DAU 用 Bitmap 精确统计。
 */
@Service
public class StatsServiceImpl implements IStatsService {

    private static final DateTimeFormatter DAY_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Override
    public Result recordVisit(String page, Long userId) {
        if (userId == null) {
            return Result.fail("缺少 userId");
        }
        String uvKey = PAGE_UV_KEY + page;
        stringRedisTemplate.opsForHyperLogLog().add(uvKey, String.valueOf(userId));
        stringRedisTemplate.expire(uvKey, 7, TimeUnit.DAYS);

        String dauKey = PAGE_DAU_KEY + LocalDate.now().format(DAY_FMT);
        stringRedisTemplate.opsForValue().setBit(dauKey, userId, true);
        stringRedisTemplate.expire(dauKey, 30, TimeUnit.DAYS);
        return Result.ok();
    }

    @Override
    public Result overview(String page, String date) {
        Long uv = stringRedisTemplate.opsForHyperLogLog().size(PAGE_UV_KEY + page);
        String day = date == null || date.isEmpty() ? LocalDate.now().format(DAY_FMT) : date.replace("-", "");
        String dauKey = PAGE_DAU_KEY + day;
        Long dau = stringRedisTemplate.execute((RedisCallback<Long>) connection ->
                connection.bitCount(dauKey.getBytes(StandardCharsets.UTF_8)));

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("page", page);
        data.put("date", day);
        data.put("uv", uv == null ? 0 : uv);
        data.put("dau", dau == null ? 0 : dau);
        return Result.ok(data);
    }
}
