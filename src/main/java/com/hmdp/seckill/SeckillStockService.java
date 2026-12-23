package com.hmdp.seckill;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.hmdp.entity.SeckillVoucher;
import com.hmdp.mapper.SeckillVoucherMapper;
import com.hmdp.mapper.VoucherOrderMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static com.hmdp.utils.RedisConstants.SECKILL_STOCK_KEY;
import static com.hmdp.utils.RedisConstants.SECKILL_USER_KEY;

/**
 * Redis 库存自愈：
 * - 接单前缺失时懒加载重建：MySQL 当前库存 - 在途请求数；
 * - 启动完成后预热所有未结束活动，避免 Redis 重启/淘汰后活动永久 -1；
 * - 对账遇到 key 缺失时也调用这里重建。
 */
@Slf4j
@Service
public class SeckillStockService {

    private static final long STOCK_TTL_DAYS = 2L;

    @Resource
    private SeckillVoucherMapper seckillVoucherMapper;

    @Resource
    private SeckillRequestService requestService;

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Autowired(required = false)
    private VoucherOrderMapper voucherOrderMapper;

    /**
     * 确保库存 key 存在；重建库存 key 时同步回填一人一单去重集合 seckill:user:{voucherId}。
     *
     * @return 当前 Redis 库存；活动不存在返回 null
     */
    public Integer ensureStock(Long voucherId) {
        String key = SECKILL_STOCK_KEY + voucherId;
        String cached = stringRedisTemplate.opsForValue().get(key);
        if (cached != null) {
            return Integer.valueOf(cached);
        }
        // 必须先数在途、再读 MySQL 库存：两次查询之间若有请求落单，结果只会偏低（少卖，对账能补）；
        // 反过来会偏高，多放人进来
        int inFlight = requestService.countInFlight(voucherId);
        SeckillVoucher voucher = seckillVoucherMapper.selectById(voucherId);
        if (voucher == null) {
            return null;
        }
        int mysqlStock = voucher.getStock() == null ? 0 : voucher.getStock();
        int stock = Math.max(0, mysqlStock - inFlight);
        Boolean created = stringRedisTemplate.opsForValue().setIfAbsent(
                key, String.valueOf(stock), STOCK_TTL_DAYS, TimeUnit.DAYS);
        if (!Boolean.TRUE.equals(created)) {
            String current = stringRedisTemplate.opsForValue().get(key);
            return current == null ? stock : Integer.valueOf(current);
        }
        rebuildUserDedupSet(voucherId);
        log.warn("Redis 库存缺失，已重建 voucherId={} mysql={} inFlight={} stock={}",
                voucherId, mysqlStock, inFlight, stock);
        return stock;
    }

    private void rebuildUserDedupSet(Long voucherId) {
        try {
            Set<String> userIds = new LinkedHashSet<>();
            List<Long> inFlightUsers = requestService.findInFlightUserIds(voucherId);
            if (inFlightUsers != null) {
                for (Long uid : inFlightUsers) {
                    if (uid != null) {
                        userIds.add(String.valueOf(uid));
                    }
                }
            }
            if (voucherOrderMapper != null) {
                List<Long> activeUsers = voucherOrderMapper.findActiveUserIdsByVoucher(voucherId);
                if (activeUsers != null) {
                    for (Long uid : activeUsers) {
                        if (uid != null) {
                            userIds.add(String.valueOf(uid));
                        }
                    }
                }
            }
            if (!userIds.isEmpty() && stringRedisTemplate.opsForSet() != null) {
                String userKey = SECKILL_USER_KEY + voucherId;
                stringRedisTemplate.opsForSet().add(userKey, userIds.toArray(new String[0]));
                stringRedisTemplate.expire(userKey, STOCK_TTL_DAYS, TimeUnit.DAYS);
            }
        } catch (Exception e) {
            log.warn("重建秒杀用户去重集合失败（不影响库存自愈，消费层兜底）voucherId={}: {}",
                    voucherId, e.getMessage());
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    public void warmUp() {
        try {
            List<SeckillVoucher> vouchers = seckillVoucherMapper.selectList(
                    new QueryWrapper<SeckillVoucher>()
                            .gt("end_time", LocalDateTime.now())
                            .last("LIMIT 500"));
            int rebuilt = 0;
            for (SeckillVoucher voucher : vouchers) {
                String key = SECKILL_STOCK_KEY + voucher.getVoucherId();
                if (!Boolean.TRUE.equals(stringRedisTemplate.hasKey(key))) {
                    ensureStock(voucher.getVoucherId());
                    rebuilt++;
                }
            }
            if (rebuilt > 0) {
                log.warn("启动预热：重建 {} 个活动库存 key", rebuilt);
            }
        } catch (Exception e) {
            log.warn("启动预热秒杀库存失败（不影响启动）：{}", e.getMessage());
        }
    }
}
