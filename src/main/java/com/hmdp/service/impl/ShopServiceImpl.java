package com.hmdp.service.impl;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONUtil;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.dto.Result;
import com.hmdp.dto.UserDTO;
import com.hmdp.entity.Shop;
import com.hmdp.internal.rag.ContentChangePublisher;
import com.hmdp.mapper.ShopMapper;
import com.hmdp.profile.UserBehaviorPublisher;
import com.hmdp.seckill.AfterCommit;
import com.hmdp.service.IShopService;
import com.hmdp.utils.SystemConstants;
import com.hmdp.utils.UserHolder;
import org.springframework.data.geo.Circle;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResult;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.geo.Metrics;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.Resource;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static com.hmdp.utils.RedisConstants.CACHE_SHOP_KEY;
import static com.hmdp.utils.RedisConstants.CACHE_SHOP_TTL;
import static com.hmdp.utils.RedisConstants.SHOP_GEO_KEY;
import static com.hmdp.utils.RedisConstants.SHOP_HEAT_KEY;

/**
 * 商铺服务：支持按 ID 缓存、按类型分页、以及基于 Redis GeoHash + 热度 ZSet 的附近搜索。
 */
@Service
public class ShopServiceImpl extends ServiceImpl<ShopMapper, Shop> implements IShopService {

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Resource
    private ContentChangePublisher contentChangePublisher;

    @Resource
    private UserBehaviorPublisher userBehaviorPublisher;

    /** 附近搜索半径（公里） */
    private static final double NEARBY_RADIUS_KM = 5.0;
    /** 热度批量脚本：一次往返取回多个商铺热度分 */
    private static final RedisScript<List> HEAT_BATCH_SCRIPT = new DefaultRedisScript<>(
            "local zsetKey = KEYS[1]\n" +
            "local result = {}\n" +
            "for i = 1, #ARGV do\n" +
            "  local score = redis.call('zscore', zsetKey, ARGV[i])\n" +
            "  if score == false then result[i] = 0 else result[i] = score end\n" +
            "end\n" +
            "return result",
            List.class);

    @Override
    public Result queryById(long id) {
        String shopJson = stringRedisTemplate.opsForValue().get(CACHE_SHOP_KEY + id);
        if (StrUtil.isNotBlank(shopJson)) {
            Shop cached = JSONUtil.toBean(shopJson, Shop.class);
            publishShopViewQuietly(cached);
            return Result.ok(cached);
        }
        Shop shop = getById(id);
        if (shop == null) {
            return Result.fail("店铺不存在");
        }
        stringRedisTemplate.opsForValue().set(CACHE_SHOP_KEY + id, JSONUtil.toJsonStr(shop), CACHE_SHOP_TTL, TimeUnit.MINUTES);
        publishShopViewQuietly(shop);
        return Result.ok(shop);
    }

    private void publishShopViewQuietly(Shop shop) {
        if (userBehaviorPublisher == null || shop == null) {
            return;
        }
        UserDTO current = UserHolder.getUser();
        if (current != null && current.getId() != null) {
            userBehaviorPublisher.shopViewed(current.getId(), shop);
        }
    }

    @Override
    @Transactional
    public Result update(Shop shop) {
        Long id = shop.getId();
        if (id == null) {
            return Result.fail("店铺id不能为空");
        }
        updateById(shop);
        stringRedisTemplate.delete(CACHE_SHOP_KEY + id);
        // 维护 Geo + 热度索引
        indexGeo(shop);
        // M5-11：事务提交后再发内容变更事件，避免消费者读到未提交的旧数据
        AfterCommit.run(() -> contentChangePublisher.shopChanged(id));
        return Result.ok();
    }

    @Override
    public boolean save(Shop shop) {
        boolean saved = super.save(shop);
        if (saved) {
            indexGeo(shop);
            if (shop.getId() != null) {
                Long shopId = shop.getId();
                AfterCommit.run(() -> contentChangePublisher.shopChanged(shopId));
            }
        }
        return saved;
    }

    /**
     * 附近商铺查询：
     * 1) Redis GeoHash 保存坐标，GEORADIUS 圆形范围查询并按距离升序返回；
     * 2) 热度分存 ZSet，通过 Lua 一次性批量取回（合并多次请求为一次往返）；
     * 3) 按「距离×0.4 + 热度分×0.6」加权综合评分排序。
     */
    @Override
    public Result queryNearby(Integer typeId, Double x, Double y, Integer current) {
        if (typeId == null || x == null || y == null) {
            return Result.fail("参数不完整");
        }
        String geoKey = SHOP_GEO_KEY + typeId;
        // 首次访问时把该类型的存量商铺一次性建立 Geo + 热度索引
        if (Boolean.FALSE.equals(stringRedisTemplate.hasKey(geoKey))) {
            List<Shop> shops = query().eq("type_id", typeId).list();
            for (Shop shop : shops) {
                indexGeo(shop);
            }
        }

        GeoResults<RedisGeoCommands.GeoLocation<String>> results = stringRedisTemplate.opsForGeo().radius(
                geoKey,
                new Circle(new Point(x, y), new Distance(NEARBY_RADIUS_KM, Metrics.KILOMETERS)),
                RedisGeoCommands.GeoRadiusCommandArgs.newGeoRadiusArgs()
                        .includeDistance().includeCoordinates().sortAscending());

        if (results == null || results.getContent().isEmpty()) {
            return Result.ok();
        }

        List<String> shopIds = new ArrayList<>(results.getContent().size());
        Map<String, Double> distanceMap = new HashMap<>();
        for (GeoResult<RedisGeoCommands.GeoLocation<String>> result : results.getContent()) {
            String shopId = result.getContent().getName();
            shopIds.add(shopId);
            distanceMap.put(shopId, result.getDistance().getValue());
        }

        // 批量取热度分（Lua 一次往返，替代逐个 ZSCORE）
        List<Object> heatScores = executeHeatBatch(SHOP_HEAT_KEY + typeId, shopIds);
        Map<String, Double> heatMap = new HashMap<>();
        for (int i = 0; i < shopIds.size(); i++) {
            Object raw = i < heatScores.size() ? heatScores.get(i) : null;
            heatMap.put(shopIds.get(i), raw == null ? 0D : Double.parseDouble(raw.toString()));
        }

        List<Shop> shopList = listByIds(shopIds);
        double maxHeat = heatMap.values().stream().mapToDouble(Double::doubleValue).max().orElse(1D);
        if (maxHeat <= 0) {
            maxHeat = 1D;
        }
        // 真实距离(km)与加权评分分开记录，避免覆盖原始距离
        Map<String, Double> weightedMap = new HashMap<>();
        for (Shop shop : shopList) {
            Double distance = distanceMap.get(String.valueOf(shop.getId()));
            Double heat = heatMap.getOrDefault(String.valueOf(shop.getId()), 0D);
            shop.setDistance(distance);
            double distanceNorm = distance == null ? 0D : Math.min(distance / NEARBY_RADIUS_KM, 1.0);
            double heatNorm = Math.min(heat / maxHeat, 1.0);
            // 距离×0.4 + 热度分×0.6（归一化后越大越优质，距离越近得分越高）
            weightedMap.put(String.valueOf(shop.getId()), (1.0 - distanceNorm) * 0.4 + heatNorm * 0.6);
        }
        shopList.sort((a, b) -> Double.compare(
                weightedMap.getOrDefault(String.valueOf(b.getId()), 0D),
                weightedMap.getOrDefault(String.valueOf(a.getId()), 0D)));

        int page = current == null || current <= 0 ? 1 : current;
        int size = SystemConstants.DEFAULT_PAGE_SIZE;
        int from = (page - 1) * size;
        int to = Math.min(from + size, shopList.size());
        List<Shop> pageData = from >= shopList.size() ? new ArrayList<>() : shopList.subList(from, to);
        return Result.ok(pageData, (long) shopList.size());
    }

    private List<Object> executeHeatBatch(String zsetKey, List<String> shopIds) {
        if (shopIds.isEmpty()) {
            return new ArrayList<>();
        }
        List<String> keys = new ArrayList<>();
        keys.add(zsetKey);
        List<String> args = new ArrayList<>(shopIds);
        return stringRedisTemplate.execute(HEAT_BATCH_SCRIPT, keys, args.toArray());
    }

    /** 建立/更新 Shop 的 Geo 空间索引与热度 ZSet。 */
    private void indexGeo(Shop shop) {
        if (shop.getId() == null || shop.getTypeId() == null || shop.getX() == null || shop.getY() == null) {
            return;
        }
        String geoKey = SHOP_GEO_KEY + shop.getTypeId();
        stringRedisTemplate.opsForGeo().add(geoKey, new Point(shop.getX(), shop.getY()), String.valueOf(shop.getId()));
        double heat = computeHeat(shop);
        stringRedisTemplate.opsForZSet().add(SHOP_HEAT_KEY + shop.getTypeId(), String.valueOf(shop.getId()), heat);
        stringRedisTemplate.expire(geoKey, 7, TimeUnit.DAYS);
        stringRedisTemplate.expire(SHOP_HEAT_KEY + shop.getTypeId(), 7, TimeUnit.DAYS);
    }

    /** 热度分：评分 + 销量 + 评论数加权。 */
    private double computeHeat(Shop shop) {
        int score = shop.getScore() == null ? 0 : shop.getScore();
        int sold = shop.getSold() == null ? 0 : shop.getSold();
        int comments = shop.getComments() == null ? 0 : shop.getComments();
        return score * 1.0 + sold * 2.0 + comments * 1.0;
    }
}
