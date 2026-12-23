package com.hmdp.profile;

import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmdp.entity.UserPreference;
import com.hmdp.internal.dto.ProfileResponse;
import com.hmdp.mapper.UserPreferenceMapper;
import com.hmdp.mq.event.payload.UserBehaviorEvent;
import com.hmdp.seckill.AfterCommit;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.Resource;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

/**
 * 用户画像领域服务（M6-02 / M6-03 / M6-04 / M6-11）。
 *
 * 规则与设计文档 3.5 / 4.6 保持一致：
 * 1. 行为权重：VIEW 0.2 / LIKE 0.5 / FAVORITE 0.8 / CLAIM 1.0 / ORDER 1.5；
 * 2. 同一标签累加后按用户维度归一化（保持相对大小且不越界 1.0）；
 * 3. 半衰期 30 天衰减：w_t = w_0 * exp(-ln(2) * days / 30)，低于阈值清理；
 * 4. 冲突与排序：按「权重 × 来源权重（明确表达 1.0 / 强行为 0.8 / 弱行为 0.3）× 新鲜度」排序，
 *    明确表达优先于弱行为；
 * 5. 读取只返回 Top 8，Redis 缓存 5 分钟，命中/未命中可观测。
 */
@Slf4j
@Service
public class UserPreferenceService {

    public static final String CACHE_PREFIX = "agent:profile:";
    public static final long CACHE_TTL_MINUTES = 5L;
    public static final double HALF_LIFE_DAYS = 30.0;
    public static final double DEFAULT_MIN_WEIGHT = 0.05;

    public static final String SOURCE_EXPLICIT = "EXPLICIT";
    public static final String SOURCE_BEHAVIOR_STRONG = "BEHAVIOR_STRONG";
    public static final String SOURCE_BEHAVIOR_WEAK = "BEHAVIOR_WEAK";

    private static final double LN2 = Math.log(2.0);
    private static final int DEFAULT_TOP_LIMIT = 8;
    private static final int MAX_LIMIT = 20;

    private static final Map<String, Double> BEHAVIOR_WEIGHTS;
    private static final Set<String> BUDGET_KEYWORDS = new HashSet<>(Arrays.asList(
            "人均50以内", "人均100以内", "人均200以内", "高端餐饮"));
    private static final Set<String> SPICY_TAGS = new HashSet<>(Arrays.asList(
            "火锅", "川菜", "湘菜", "串串", "辣", "麻辣"));

    static {
        Map<String, Double> weights = new HashMap<>();
        weights.put(UserBehaviorEvent.VIEW, 0.2);
        weights.put(UserBehaviorEvent.LIKE, 0.5);
        weights.put(UserBehaviorEvent.FAVORITE, 0.8);
        weights.put(UserBehaviorEvent.CLAIM, 1.0);
        weights.put(UserBehaviorEvent.ORDER, 1.5);
        BEHAVIOR_WEIGHTS = Collections.unmodifiableMap(weights);
    }

    @Resource
    private UserPreferenceMapper preferenceMapper;

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Resource
    private ObjectMapper objectMapper;

    @Value("${hmdp.profile.min-weight:0.05}")
    private double minWeight = DEFAULT_MIN_WEIGHT;

    private final AtomicLong cacheHits = new AtomicLong();
    private final AtomicLong cacheMisses = new AtomicLong();
    private Counter hitCounter;
    private Counter missCounter;

    @Autowired(required = false)
    public void setMeterRegistry(MeterRegistry registry) {
        if (registry != null) {
            this.hitCounter = Counter.builder("hmdp.agent.profile.cache")
                    .tag("result", "hit")
                    .register(registry);
            this.missCounter = Counter.builder("hmdp.agent.profile.cache")
                    .tag("result", "miss")
                    .register(registry);
        }
    }

    /**
     * 消费一条用户行为事件并更新画像（M6-02）。
     * 在同一数据库事务中由 BehaviorConsumer 调用。
     */
    @Transactional
    public void applyBehavior(Long userId, UserBehaviorEvent event) {
        if (userId == null || event == null) {
            return;
        }
        List<String> tags = UserBehaviorPublisher.sanitizeTags(event.getTags());
        if (tags.isEmpty()) {
            return;
        }
        String behavior = event.getBehavior() == null ? "" : event.getBehavior().toUpperCase();
        double delta = behaviorWeight(behavior);
        if (delta <= 0) {
            return;
        }
        String source = UserBehaviorEvent.VIEW.equals(behavior)
                ? SOURCE_BEHAVIOR_WEAK : SOURCE_BEHAVIOR_STRONG;
        String evidence = buildEvidence(behavior, event.getTargetType(), event.getTargetId());
        LocalDateTime now = LocalDateTime.now();

        for (String tag : tags) {
            UserPreference existing = preferenceMapper.findByUserAndTag(userId, tag);
            if (existing == null) {
                UserPreference pref = new UserPreference()
                        .setUserId(userId)
                        .setTag(tag)
                        .setCategory(inferCategory(tag))
                        .setWeight(scale(delta))
                        .setSource(source)
                        .setEvidence(evidence)
                        .setCreatedAt(now)
                        .setUpdatedAt(now);
                preferenceMapper.insert(pref);
            } else {
                double current = existing.getWeight() == null ? 0.0 : existing.getWeight().doubleValue();
                double next = current + delta;
                // 明确表达的标签不被弱行为降级
                String mergedSource = SOURCE_EXPLICIT.equalsIgnoreCase(existing.getSource())
                        ? SOURCE_EXPLICIT : upgradeSource(existing.getSource(), source);
                preferenceMapper.update(null, new UpdateWrapper<UserPreference>()
                        .eq("id", existing.getId())
                        .set("weight", scale(next))
                        .set("source", mergedSource)
                        .set("category", inferCategory(tag))
                        .set("evidence", evidence)
                        .set("updated_at", now));
            }
        }

        normalizeUserWeights(userId, now);
        AfterCommit.run(() -> evictCache(userId));
    }

    /**
     * 用户明确表达偏好（M6-04 / PUT /internal/agent/profile）。
     * 来源权重最高（EXPLICIT），并处理显式冲突（如“不吃辣”清理弱行为辣类标签）。
     */
    @Transactional
    public ProfileResponse updateExplicit(Long userId, List<String> rawTags, String evidence) {
        List<String> tags = UserBehaviorPublisher.sanitizeTags(rawTags);
        LocalDateTime now = LocalDateTime.now();
        String safeEvidence = sanitizeEvidence(evidence);

        for (String tag : tags) {
            resolveExplicitConflict(userId, tag);
            UserPreference existing = preferenceMapper.findByUserAndTag(userId, tag);
            if (existing == null) {
                UserPreference pref = new UserPreference()
                        .setUserId(userId)
                        .setTag(tag)
                        .setCategory(inferCategory(tag))
                        .setWeight(scale(1.0))
                        .setSource(SOURCE_EXPLICIT)
                        .setEvidence(safeEvidence)
                        .setCreatedAt(now)
                        .setUpdatedAt(now);
                preferenceMapper.insert(pref);
            } else {
                preferenceMapper.update(null, new UpdateWrapper<UserPreference>()
                        .eq("id", existing.getId())
                        .set("weight", scale(1.0))
                        .set("source", SOURCE_EXPLICIT)
                        .set("category", inferCategory(tag))
                        .set("evidence", safeEvidence)
                        .set("updated_at", now));
            }
        }
        evictCache(userId);
        return getProfile(userId, DEFAULT_TOP_LIMIT);
    }

    /**
     * 读取用户 Top N 画像（M6-04）：
     * - 仅返回不超过 limit（默认 8）个有效标签；
     * - 过滤低于阈值的标签；
     * - 冲突与排序按「权重 × 来源权重 × 新鲜度」；
     * - Redis 缓存 5 分钟，记录命中/未命中指标。
     */
    public ProfileResponse getProfile(Long userId, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, MAX_LIMIT));
        String cacheKey = CACHE_PREFIX + userId;
        if (stringRedisTemplate != null && objectMapper != null) {
            try {
                String cached = stringRedisTemplate.opsForValue().get(cacheKey);
                if (cached != null && !cached.isEmpty()) {
                    ProfileResponse response = objectMapper.readValue(cached, ProfileResponse.class);
                    recordCacheHit();
                    return truncate(response, safeLimit);
                }
            } catch (Exception e) {
                log.debug("读取画像缓存失败 userId={}", userId, e);
            }
        }
        recordCacheMiss();

        List<UserPreference> all = preferenceMapper.findAllByUser(userId);
        LocalDateTime now = LocalDateTime.now();
        List<UserPreference> ranked = rankAndFilter(all, now, minWeight);

        LocalDateTime updatedAt = ranked.stream()
                .map(UserPreference::getUpdatedAt)
                .filter(Objects::nonNull)
                .max(LocalDateTime::compareTo)
                .orElse(null);

        List<ProfileResponse.Tag> tags = ranked.stream()
                .limit(MAX_LIMIT)
                .map(item -> new ProfileResponse.Tag(
                        item.getTag(),
                        ProfileResponse.weight(item.getWeight()),
                        item.getCategory(),
                        item.getSource()))
                .collect(Collectors.toList());

        ProfileResponse full = new ProfileResponse(userId, tags, updatedAt);
        cacheProfile(cacheKey, full);
        return truncate(full, safeLimit);
    }

    /** 列出用户全部偏好明细（用于 M6-11 “查看我的偏好”接口）。 */
    public List<UserPreference> listDetailed(Long userId) {
        List<UserPreference> all = preferenceMapper.findAllByUser(userId);
        return rankAndFilter(all, LocalDateTime.now(), minWeight);
    }

    /** 清空用户全部偏好并失效缓存（M6-11）。 */
    @Transactional
    public int clearPreferences(Long userId) {
        int deleted = preferenceMapper.deleteByUser(userId);
        AfterCommit.run(() -> evictCache(userId));
        // 同步再删一次，避免非事务单测中 AfterCommit 立即执行后残留
        evictCache(userId);
        return deleted;
    }

    /**
     * 每日衰减任务（M6-03）：半衰期 30 天，低于阈值清理。
     * 返回本轮更新与清理的统计。
     */
    @Transactional
    public DecaySummary decayAll(LocalDateTime now) {
        LocalDateTime ref = now == null ? LocalDateTime.now() : now;
        List<UserPreference> all = preferenceMapper.selectList(null);
        int updated = 0;
        int removed = 0;
        Set<Long> affectedUsers = new HashSet<>();

        for (UserPreference pref : all) {
            if (pref.getUpdatedAt() == null || pref.getWeight() == null) {
                continue;
            }
            double days = Math.max(0.0, Duration.between(pref.getUpdatedAt(), ref).toMinutes() / (60.0 * 24.0));
            if (days < 0.01) {
                continue;
            }
            double decayed = decayWeight(pref.getWeight().doubleValue(), days);
            affectedUsers.add(pref.getUserId());
            if (decayed < minWeight) {
                preferenceMapper.deleteById(pref.getId());
                removed++;
            } else {
                preferenceMapper.update(null, new UpdateWrapper<UserPreference>()
                        .eq("id", pref.getId())
                        .set("weight", scale(decayed))
                        .set("updated_at", ref));
                updated++;
            }
        }
        for (Long userId : affectedUsers) {
            evictCache(userId);
        }
        return new DecaySummary(all.size(), updated, removed, affectedUsers.size());
    }

    /** 半衰期 30 天衰减公式：w_t = w_0 * exp(-ln(2) * days / 30)。 */
    public static double decayWeight(double initialWeight, double days) {
        if (initialWeight <= 0) {
            return 0.0;
        }
        if (days <= 0) {
            return initialWeight;
        }
        return initialWeight * Math.exp(-LN2 * days / HALF_LIFE_DAYS);
    }

    /** 有效排序分：weight × sourceWeight × freshness。 */
    public static double effectiveScore(UserPreference pref, LocalDateTime now) {
        if (pref == null || pref.getWeight() == null) {
            return 0.0;
        }
        double weight = pref.getWeight().doubleValue();
        double sourceWeight = sourceWeight(pref.getSource());
        double days = pref.getUpdatedAt() == null
                ? 0.0
                : Math.max(0.0, Duration.between(pref.getUpdatedAt(), now).toMinutes() / (60.0 * 24.0));
        double freshness = Math.exp(-LN2 * days / HALF_LIFE_DAYS);
        return weight * sourceWeight * freshness;
    }

    public static double sourceWeight(String source) {
        if (source == null) {
            return 0.5;
        }
        String normalized = source.trim().toUpperCase();
        if (SOURCE_EXPLICIT.equals(normalized)) {
            return 1.0;
        }
        if (SOURCE_BEHAVIOR_STRONG.equals(normalized) || "STRONG".equals(normalized)) {
            return 0.8;
        }
        if (SOURCE_BEHAVIOR_WEAK.equals(normalized) || "WEAK".equals(normalized)) {
            return 0.3;
        }
        return 0.5;
    }

    public static double behaviorWeight(String behavior) {
        if (behavior == null) {
            return 0.0;
        }
        return BEHAVIOR_WEIGHTS.getOrDefault(behavior.trim().toUpperCase(), 0.0);
    }

    public static List<UserPreference> rankAndFilter(List<UserPreference> items, LocalDateTime now, double threshold) {
        if (items == null || items.isEmpty()) {
            return Collections.emptyList();
        }
        boolean hasNoSpicyExplicit = items.stream().anyMatch(
                p -> SOURCE_EXPLICIT.equalsIgnoreCase(p.getSource()) && "不吃辣".equals(p.getTag()));
        List<UserPreference> filtered = new ArrayList<>();
        for (UserPreference item : items) {
            if (item == null || item.getWeight() == null) {
                continue;
            }
            if (item.getWeight().doubleValue() < threshold) {
                continue;
            }
            // 明确表达“不吃辣”时，屏蔽弱行为推断的辣味标签
            if (hasNoSpicyExplicit
                    && !SOURCE_EXPLICIT.equalsIgnoreCase(item.getSource())
                    && SPICY_TAGS.contains(item.getTag())) {
                continue;
            }
            filtered.add(item);
        }
        filtered.sort(Comparator
                .comparingDouble((UserPreference p) -> effectiveScore(p, now)).reversed()
                .thenComparing(p -> p.getUpdatedAt() == null ? LocalDateTime.MIN : p.getUpdatedAt(),
                        Comparator.reverseOrder()));
        return filtered;
    }

    public long getCacheHits() {
        return cacheHits.get();
    }

    public long getCacheMisses() {
        return cacheMisses.get();
    }

    public void evictCache(Long userId) {
        if (userId == null || stringRedisTemplate == null) {
            return;
        }
        try {
            stringRedisTemplate.delete(CACHE_PREFIX + userId);
        } catch (RuntimeException e) {
            log.debug("失效画像缓存失败 userId={}", userId, e);
        }
    }

    private void normalizeUserWeights(Long userId, LocalDateTime now) {
        List<UserPreference> prefs = preferenceMapper.findAllByUser(userId);
        if (prefs.isEmpty()) {
            return;
        }
        double max = prefs.stream()
                .map(UserPreference::getWeight)
                .filter(Objects::nonNull)
                .mapToDouble(BigDecimal::doubleValue)
                .max()
                .orElse(0.0);
        if (max <= 1.0) {
            return;
        }
        for (UserPreference pref : prefs) {
            double current = pref.getWeight() == null ? 0.0 : pref.getWeight().doubleValue();
            double normalized = current / max;
            preferenceMapper.update(null, new UpdateWrapper<UserPreference>()
                    .eq("id", pref.getId())
                    .set("weight", scale(normalized))
                    .set("updated_at", pref.getUpdatedAt() == null ? now : pref.getUpdatedAt()));
        }
    }

    private void resolveExplicitConflict(Long userId, String explicitTag) {
        if ("不吃辣".equals(explicitTag)) {
            List<UserPreference> all = preferenceMapper.findAllByUser(userId);
            for (UserPreference pref : all) {
                if (!SOURCE_EXPLICIT.equalsIgnoreCase(pref.getSource())
                        && SPICY_TAGS.contains(pref.getTag())) {
                    preferenceMapper.deleteById(pref.getId());
                }
            }
        }
        if (BUDGET_KEYWORDS.contains(explicitTag) || explicitTag.startsWith("人均")) {
            List<UserPreference> all = preferenceMapper.findAllByUser(userId);
            for (UserPreference pref : all) {
                if (!explicitTag.equals(pref.getTag())
                        && "budget".equals(pref.getCategory())
                        && !SOURCE_EXPLICIT.equalsIgnoreCase(pref.getSource())) {
                    preferenceMapper.deleteById(pref.getId());
                }
            }
        }
    }

    private String upgradeSource(String existing, String incoming) {
        if (SOURCE_EXPLICIT.equalsIgnoreCase(existing)) {
            return SOURCE_EXPLICIT;
        }
        if (SOURCE_BEHAVIOR_STRONG.equalsIgnoreCase(existing) || SOURCE_BEHAVIOR_STRONG.equalsIgnoreCase(incoming)) {
            return SOURCE_BEHAVIOR_STRONG;
        }
        return SOURCE_BEHAVIOR_WEAK;
    }

    private String inferCategory(String tag) {
        if (tag == null) {
            return "general";
        }
        if (tag.startsWith("人均") || tag.contains("预算") || "高端餐饮".equals(tag)) {
            return "budget";
        }
        if (tag.contains("辣") || tag.contains("清淡") || tag.contains("甜")) {
            return "taste";
        }
        if (tag.endsWith("区") || tag.endsWith("街") || tag.endsWith("路") || tag.contains("商圈")) {
            return "area";
        }
        return "cuisine";
    }

    private String buildEvidence(String behavior, String targetType, Long targetId) {
        String text = behavior + ":" + (targetType == null ? "item" : targetType) + ":" + targetId;
        return text.length() > 250 ? text.substring(0, 250) : text;
    }

    private String sanitizeEvidence(String evidence) {
        if (evidence == null || evidence.trim().isEmpty()) {
            return "用户明确表达";
        }
        String masked = evidence.trim().replaceAll("1[3-9]\\d{9}", "1**********");
        return masked.length() > 200 ? masked.substring(0, 200) : masked;
    }

    private void cacheProfile(String key, ProfileResponse response) {
        if (stringRedisTemplate == null || objectMapper == null) {
            return;
        }
        try {
            String json = objectMapper.writeValueAsString(response);
            stringRedisTemplate.opsForValue().set(key, json, CACHE_TTL_MINUTES, TimeUnit.MINUTES);
        } catch (Exception e) {
            log.debug("写入画像缓存失败 key={}", key, e);
        }
    }

    private ProfileResponse truncate(ProfileResponse response, int limit) {
        if (response == null || response.getTags() == null || response.getTags().size() <= limit) {
            return response;
        }
        return new ProfileResponse(
                response.getUserId(),
                new ArrayList<>(response.getTags().subList(0, limit)),
                response.getUpdatedAt());
    }

    private void recordCacheHit() {
        cacheHits.incrementAndGet();
        if (hitCounter != null) {
            hitCounter.increment();
        }
    }

    private void recordCacheMiss() {
        cacheMisses.incrementAndGet();
        if (missCounter != null) {
            missCounter.increment();
        }
    }

    private BigDecimal scale(double value) {
        double clamped = Math.max(0.0, Math.min(99.9999, value));
        return BigDecimal.valueOf(clamped).setScale(4, RoundingMode.HALF_UP);
    }

    public static final class DecaySummary {
        private final int scanned;
        private final int updated;
        private final int removed;
        private final int affectedUsers;

        public DecaySummary(int scanned, int updated, int removed, int affectedUsers) {
            this.scanned = scanned;
            this.updated = updated;
            this.removed = removed;
            this.affectedUsers = affectedUsers;
        }

        public int getScanned() {
            return scanned;
        }

        public int getUpdated() {
            return updated;
        }

        public int getRemoved() {
            return removed;
        }

        public int getAffectedUsers() {
            return affectedUsers;
        }
    }
}
