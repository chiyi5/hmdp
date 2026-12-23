package com.hmdp.profile;

import com.hmdp.entity.Blog;
import com.hmdp.entity.Shop;
import com.hmdp.entity.ShopType;
import com.hmdp.entity.Voucher;
import com.hmdp.mapper.ShopMapper;
import com.hmdp.mapper.ShopTypeMapper;
import com.hmdp.mapper.VoucherMapper;
import com.hmdp.mq.constant.MqConstants;
import com.hmdp.mq.event.EventEnvelope;
import com.hmdp.mq.event.EventType;
import com.hmdp.mq.event.payload.UserBehaviorEvent;
import com.hmdp.mq.producer.MessageProducer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 用户行为事件发布器（M6-01）。
 *
 * 刻意采用异步发送且容忍少量丢失：画像只需要“大致准确”，不能为了每次浏览
 * 引入同步等待或事务消息拖慢主流程（设计文档 3.5）。
 */
@Slf4j
@Component
public class UserBehaviorPublisher {

    private static final List<String> FOOD_KEYWORDS = Arrays.asList(
            "火锅", "川菜", "烤肉", "日料", "日本料理", "咖啡", "甜品", "烧烤",
            "小龙虾", "自助", "早茶", "面馆", "粤菜", "湘菜", "西餐", "奶茶", "串串", "海鲜", "茶餐厅"
    );

    @Resource
    private MessageProducer messageProducer;

    @Resource
    private ShopMapper shopMapper;

    @Resource
    private ShopTypeMapper shopTypeMapper;

    @Resource
    private VoucherMapper voucherMapper;

    public void shopViewed(Long userId, Shop shop) {
        if (userId == null || shop == null || shop.getId() == null) {
            return;
        }
        List<String> tags = extractShopTags(shop);
        publish(userId, UserBehaviorEvent.VIEW, MqConstants.Tags.VIEW, "shop", shop.getId(),
                tags, shop.getId(), shop.getTypeId(), "hmdp-shop-service");
    }

    public void blogLiked(Long userId, Blog blog) {
        if (userId == null || blog == null || blog.getId() == null) {
            return;
        }
        Shop shop = blog.getShopId() == null ? null : loadShopQuietly(blog.getShopId());
        List<String> tags = extractBlogTags(blog, shop);
        publish(userId, UserBehaviorEvent.LIKE, MqConstants.Tags.LIKE, "blog", blog.getId(),
                tags, shop == null ? blog.getShopId() : shop.getId(), shop == null ? null : shop.getTypeId(),
                "hmdp-blog-service");
    }

    public void blogFavorited(Long userId, Blog blog) {
        if (userId == null || blog == null || blog.getId() == null) {
            return;
        }
        Shop shop = blog.getShopId() == null ? null : loadShopQuietly(blog.getShopId());
        List<String> tags = extractBlogTags(blog, shop);
        publish(userId, UserBehaviorEvent.FAVORITE, MqConstants.Tags.FAVORITE, "blog", blog.getId(),
                tags, shop == null ? blog.getShopId() : shop.getId(), shop == null ? null : shop.getTypeId(),
                "hmdp-blog-service");
    }

    public void voucherClaimed(Long userId, Voucher voucher) {
        if (userId == null || voucher == null || voucher.getId() == null) {
            return;
        }
        Shop shop = voucher.getShopId() == null ? null : loadShopQuietly(voucher.getShopId());
        List<String> tags = shop == null ? extractTextKeywords(voucher.getTitle()) : extractShopTags(shop);
        if (tags.isEmpty()) {
            tags = Collections.singletonList("优惠券");
        }
        publish(userId, UserBehaviorEvent.CLAIM, MqConstants.Tags.CLAIM, "voucher", voucher.getId(),
                tags, shop == null ? voucher.getShopId() : shop.getId(), shop == null ? null : shop.getTypeId(),
                "hmdp-voucher-service");
    }

    public void orderCreated(Long userId, Long orderId, Long voucherId) {
        if (userId == null || orderId == null) {
            return;
        }
        Voucher voucher = voucherId == null ? null : loadVoucherQuietly(voucherId);
        Shop shop = voucher != null && voucher.getShopId() != null ? loadShopQuietly(voucher.getShopId()) : null;
        List<String> tags = shop == null ? Collections.singletonList("秒杀优惠") : extractShopTags(shop);
        publish(userId, UserBehaviorEvent.ORDER, MqConstants.Tags.ORDER, "order", orderId,
                tags, shop == null ? (voucher == null ? null : voucher.getShopId()) : shop.getId(),
                shop == null ? null : shop.getTypeId(), "hmdp-order-consumer");
    }

    /** 直接按载荷发送，供测试与外部调用复用。 */
    public void publish(Long userId, String behavior, String mqTag, String targetType, Long targetId,
                        List<String> tags, Long shopId, Long typeId, String producerName) {
        if (userId == null || behavior == null || targetId == null) {
            return;
        }
        List<String> cleanTags = sanitizeTags(tags);
        if (cleanTags.isEmpty()) {
            return;
        }
        try {
            UserBehaviorEvent payload = new UserBehaviorEvent(
                    behavior, targetType, targetId, cleanTags, shopId, typeId);
            EventEnvelope<UserBehaviorEvent> event = EventEnvelope.of(
                    EventType.USER_BEHAVIOR, producerName, userId, payload);
            String key = userId + ":" + behavior + ":" + targetId;
            messageProducer.sendAsync(MqConstants.Topics.USER_BEHAVIOR, mqTag, key, event)
                    .whenComplete((outcome, error) -> {
                        if (error != null || outcome == null || !outcome.isOk()) {
                            log.debug("用户行为事件发送失败 userId={} behavior={} targetId={}",
                                    userId, behavior, targetId);
                        }
                    });
        } catch (RuntimeException e) {
            log.debug("用户行为事件提交异常 userId={} behavior={}", userId, behavior, e);
        }
    }

    public List<String> extractShopTags(Shop shop) {
        Set<String> tags = new LinkedHashSet<>();
        if (shop == null) {
            return new ArrayList<>();
        }
        if (shop.getTypeId() != null && shopTypeMapper != null) {
            try {
                ShopType type = shopTypeMapper.selectById(shop.getTypeId());
                if (type != null && type.getName() != null && !type.getName().trim().isEmpty()) {
                    tags.add(type.getName().trim());
                }
            } catch (RuntimeException ignored) {
                // 单测或容错场景允许降级
            }
        }
        if (shop.getName() != null) {
            tags.addAll(extractTextKeywords(shop.getName()));
        }
        if (shop.getArea() != null && !shop.getArea().trim().isEmpty()) {
            String area = shop.getArea().trim();
            if (area.length() <= 16) {
                tags.add(area);
            }
        }
        if (shop.getAvgPrice() != null && shop.getAvgPrice() > 0) {
            long price = shop.getAvgPrice();
            if (price <= 50) {
                tags.add("人均50以内");
            } else if (price <= 100) {
                tags.add("人均100以内");
            } else if (price <= 200) {
                tags.add("人均200以内");
            } else {
                tags.add("高端餐饮");
            }
        }
        return sanitizeTags(new ArrayList<>(tags));
    }

    public List<String> extractBlogTags(Blog blog, Shop shop) {
        Set<String> tags = new LinkedHashSet<>();
        if (shop != null) {
            tags.addAll(extractShopTags(shop));
        }
        if (blog != null) {
            tags.addAll(extractTextKeywords(blog.getTitle()));
            tags.addAll(extractTextKeywords(blog.getContent()));
        }
        if (tags.isEmpty()) {
            tags.add("探店");
        }
        return sanitizeTags(new ArrayList<>(tags));
    }

    public static List<String> extractTextKeywords(String text) {
        if (text == null || text.isEmpty()) {
            return Collections.emptyList();
        }
        List<String> found = new ArrayList<>();
        for (String keyword : FOOD_KEYWORDS) {
            if (text.contains(keyword)) {
                found.add(keyword);
            }
        }
        return found;
    }

    public static List<String> sanitizeTags(List<String> rawTags) {
        if (rawTags == null || rawTags.isEmpty()) {
            return Collections.emptyList();
        }
        Set<String> clean = new LinkedHashSet<>();
        for (String raw : rawTags) {
            if (raw == null) {
                continue;
            }
            String trimmed = raw.trim();
            if (trimmed.isEmpty() || trimmed.length() > 32) {
                continue;
            }
            // 防 PII 泄漏：不把手机号/纯数字串写入画像标签
            if (trimmed.matches(".*1[3-9]\\d{9}.*") || trimmed.matches("\\d{6,}")) {
                continue;
            }
            clean.add(trimmed);
            if (clean.size() >= 6) {
                break;
            }
        }
        return new ArrayList<>(clean);
    }

    private Shop loadShopQuietly(Long shopId) {
        if (shopId == null || shopMapper == null) {
            return null;
        }
        try {
            return shopMapper.selectById(shopId);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private Voucher loadVoucherQuietly(Long voucherId) {
        if (voucherId == null || voucherMapper == null) {
            return null;
        }
        try {
            return voucherMapper.selectById(voucherId);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
