package com.hmdp.internal.read;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.hmdp.dto.Result;
import com.hmdp.entity.Shop;
import com.hmdp.entity.UserPreference;
import com.hmdp.entity.Voucher;
import com.hmdp.internal.api.InternalApiException;
import com.hmdp.internal.api.InternalErrorCode;
import com.hmdp.internal.dto.ListResult;
import com.hmdp.internal.dto.ProfileResponse;
import com.hmdp.internal.dto.ShopDetail;
import com.hmdp.internal.dto.ShopSummary;
import com.hmdp.internal.dto.VoucherSummary;
import com.hmdp.mapper.UserPreferenceMapper;
import com.hmdp.profile.UserPreferenceService;
import com.hmdp.seckill.SeckillResultService;
import com.hmdp.seckill.SeckillResultVO;
import com.hmdp.service.ISeckillVoucherService;
import com.hmdp.service.IShopService;
import com.hmdp.service.IVoucherService;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 内部只读工具的服务层（M3-04）。
 *
 * 约束：所有 userId 来自委托令牌；结果最多 5 条，字段裁剪为 Agent 需要的摘要，
 * 避免把整张表或实体内部字段通过工具暴露给模型。
 */
@Service
public class InternalAgentReadService {

    private static final int MAX_ITEMS = 5;
    private static final int MAX_PROFILE_TAGS = 20;

    @Resource
    private IShopService shopService;

    @Resource
    private IVoucherService voucherService;

    @Resource
    private ISeckillVoucherService seckillVoucherService;

    @Resource
    private SeckillResultService seckillResultService;

    @Resource
    private UserPreferenceMapper userPreferenceMapper;

    @Resource
    private UserPreferenceService userPreferenceService;

    public ListResult<ShopSummary> searchShops(String keyword, Long typeId, Double x, Double y,
                                               Long maxAvgPrice, String sortBy, int page) {
        int safePage = Math.max(1, page);

        if (x != null && y != null && typeId != null) {
            // 有坐标时复用 Geo + 热度排序；再在内存里做关键词/价格过滤
            Result nearby = shopService.queryNearby(typeId.intValue(), x, y, 1);
            List<Shop> shops = nearby != null && Boolean.TRUE.equals(nearby.getSuccess())
                    && nearby.getData() instanceof List ? castShops(nearby.getData()) : new ArrayList<>();
            List<Shop> filtered = shops.stream()
                    .filter(shop -> keyword == null || keyword.isEmpty()
                            || (shop.getName() != null && shop.getName().contains(keyword)))
                    .filter(shop -> maxAvgPrice == null
                            || (shop.getAvgPrice() != null && shop.getAvgPrice() <= maxAvgPrice))
                    .collect(Collectors.toList());
            int total = filtered.size();
            List<ShopSummary> items = filtered.stream()
                    .skip((long) (safePage - 1) * MAX_ITEMS)
                    .limit(MAX_ITEMS)
                    .map(ShopSummary::from)
                    .collect(Collectors.toList());
            return ListResult.of(items, total);
        }

        QueryWrapper<Shop> wrapper = new QueryWrapper<>();
        if (keyword != null && !keyword.trim().isEmpty()) {
            wrapper.like("name", keyword.trim());
        }
        if (typeId != null) {
            wrapper.eq("type_id", typeId);
        }
        if (maxAvgPrice != null) {
            wrapper.le("avg_price", maxAvgPrice);
        }
        if ("price".equalsIgnoreCase(sortBy)) {
            wrapper.orderByAsc("avg_price");
        } else {
            wrapper.orderByDesc("score").orderByDesc("sold");
        }
        int total = shopService.count(wrapper);
        Page<Shop> result = shopService.page(new Page<>(safePage, MAX_ITEMS), wrapper);
        List<ShopSummary> items = result.getRecords().stream()
                .map(ShopSummary::from).collect(Collectors.toList());
        return ListResult.of(items, total);
    }

    public ShopDetail shopDetail(Long shopId) {
        if (shopId == null || shopId <= 0) {
            throw new InternalApiException(InternalErrorCode.INVALID_ARGUMENT, "shopId 不合法");
        }
        Result result = shopService.queryById(shopId);
        if (result == null || !Boolean.TRUE.equals(result.getSuccess()) || !(result.getData() instanceof Shop)) {
            throw new InternalApiException(InternalErrorCode.NOT_FOUND, "店铺不存在");
        }
        Shop shop = (Shop) result.getData();
        List<Voucher> vouchers = loadVouchers(shopId);
        return ShopDetail.from(shop, vouchers.stream().limit(MAX_ITEMS).collect(Collectors.toList()));
    }

    public ListResult<VoucherSummary> listVouchers(Long shopId, Long voucherId, int limit) {
        int safeLimit = clamp(limit, 1, MAX_ITEMS);
        if (voucherId != null) {
            Voucher voucher = voucherService.getById(voucherId);
            if (voucher == null || voucher.getStatus() == null || voucher.getStatus() != 1) {
                throw new InternalApiException(InternalErrorCode.VOUCHER_NOT_FOUND, "优惠券不存在或已失效");
            }
            fillSeckillFields(voucher);
            return ListResult.of(Collections.singletonList(VoucherSummary.from(voucher)), 1);
        }
        if (shopId == null) {
            throw new InternalApiException(InternalErrorCode.INVALID_ARGUMENT,
                    "shopId 与 voucherId 至少提供一个");
        }
        List<Voucher> vouchers = loadVouchers(shopId);
        int total = vouchers.size();
        List<VoucherSummary> items = vouchers.stream()
                .limit(safeLimit).map(VoucherSummary::from).collect(Collectors.toList());
        return ListResult.of(items, total);
    }

    public SeckillResultVO orderResult(String requestId, Long userId) {
        if (requestId == null || requestId.trim().isEmpty()) {
            throw new InternalApiException(InternalErrorCode.INVALID_ARGUMENT, "requestId 不能为空");
        }
        SeckillResultVO result = seckillResultService.query(requestId, userId);
        if (result == null) {
            throw new InternalApiException(InternalErrorCode.ORDER_NOT_FOUND, "未找到该秒杀请求");
        }
        return result;
    }

    public ProfileResponse profile(Long userId, int limit) {
        int safeLimit = clamp(limit, 1, MAX_PROFILE_TAGS);
        if (userPreferenceService != null) {
            return userPreferenceService.getProfile(userId, safeLimit);
        }
        List<UserPreference> preferences = userPreferenceMapper.findTop(userId, safeLimit);
        LocalDateTime updatedAt = preferences.stream()
                .map(UserPreference::getUpdatedAt)
                .filter(java.util.Objects::nonNull)
                .max(LocalDateTime::compareTo)
                .orElse(null);
        List<ProfileResponse.Tag> tags = preferences.stream()
                .map(item -> new ProfileResponse.Tag(item.getTag(), ProfileResponse.weight(item.getWeight())))
                .collect(Collectors.toList());
        return new ProfileResponse(userId, tags, updatedAt);
    }

    private List<Voucher> loadVouchers(Long shopId) {
        Result result = voucherService.queryVoucherOfShop(shopId);
        if (result == null || !Boolean.TRUE.equals(result.getSuccess()) || !(result.getData() instanceof List)) {
            return new ArrayList<>();
        }
        @SuppressWarnings("unchecked")
        List<Voucher> vouchers = (List<Voucher>) result.getData();
        fillSeckillFieldsBatch(vouchers);
        return vouchers;
    }

    /** M7-07：消除秒杀券扩展字段 N+1 查询，改为一次 listByIds 批量加载。 */
    private void fillSeckillFieldsBatch(List<Voucher> vouchers) {
        List<Long> seckillIds = vouchers.stream()
                .filter(v -> v.getType() != null && v.getType() == 1 && v.getId() != null)
                .map(Voucher::getId)
                .distinct()
                .collect(Collectors.toList());
        if (seckillIds.isEmpty()) {
            return;
        }
        List<com.hmdp.entity.SeckillVoucher> rows = seckillVoucherService.listByIds(seckillIds);
        if (rows == null || rows.isEmpty()) {
            return;
        }
        java.util.Map<Long, com.hmdp.entity.SeckillVoucher> byId = rows.stream()
                .filter(r -> r != null && r.getVoucherId() != null)
                .collect(Collectors.toMap(
                        com.hmdp.entity.SeckillVoucher::getVoucherId, r -> r, (a, b) -> a));
        for (Voucher voucher : vouchers) {
            if (voucher.getType() != null && voucher.getType() == 1 && voucher.getId() != null) {
                com.hmdp.entity.SeckillVoucher seckill = byId.get(voucher.getId());
                if (seckill != null) {
                    voucher.setStock(seckill.getStock());
                    voucher.setBeginTime(seckill.getBeginTime());
                    voucher.setEndTime(seckill.getEndTime());
                }
            }
        }
    }

    private void fillSeckillFields(Voucher voucher) {
        if (voucher.getType() == null || voucher.getType() != 1 || voucher.getId() == null) {
            return;
        }
        com.hmdp.entity.SeckillVoucher seckill = seckillVoucherService.getById(voucher.getId());
        if (seckill != null) {
            voucher.setStock(seckill.getStock());
            voucher.setBeginTime(seckill.getBeginTime());
            voucher.setEndTime(seckill.getEndTime());
        }
    }

    @SuppressWarnings("unchecked")
    private List<Shop> castShops(Object data) {
        return (List<Shop>) data;
    }

    private int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
