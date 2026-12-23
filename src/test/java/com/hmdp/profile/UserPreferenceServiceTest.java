package com.hmdp.profile;

import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmdp.entity.UserPreference;
import com.hmdp.internal.dto.ProfileResponse;
import com.hmdp.mapper.UserPreferenceMapper;
import com.hmdp.mq.event.payload.UserBehaviorEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class UserPreferenceServiceTest {

    private UserPreferenceMapper mapper;
    private StringRedisTemplate redis;
    private ValueOperations<String, String> valueOps;
    private UserPreferenceService service;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        mapper = Mockito.mock(UserPreferenceMapper.class);
        redis = Mockito.mock(StringRedisTemplate.class);
        valueOps = Mockito.mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valueOps);

        service = new UserPreferenceService();
        ReflectionTestUtils.setField(service, "preferenceMapper", mapper);
        ReflectionTestUtils.setField(service, "stringRedisTemplate", redis);
        ReflectionTestUtils.setField(service, "objectMapper", new ObjectMapper().findAndRegisterModules());
        ReflectionTestUtils.setField(service, "minWeight", 0.05);
    }

    @Test
    void decayWeightHalfLife30Days() {
        double after30 = UserPreferenceService.decayWeight(1.0, 30.0);
        assertEquals(0.5, after30, 0.0001);
        double after60 = UserPreferenceService.decayWeight(1.0, 60.0);
        assertEquals(0.25, after60, 0.0001);
    }

    @Test
    void explicitPreferenceOutranksWeakBehaviorAndFiltersConflictingSpicy() {
        LocalDateTime now = LocalDateTime.now();
        UserPreference weakHotpot = new UserPreference()
                .setId(1L).setUserId(10L).setTag("火锅")
                .setWeight(BigDecimal.valueOf(0.8))
                .setSource(UserPreferenceService.SOURCE_BEHAVIOR_WEAK)
                .setUpdatedAt(now);
        UserPreference weakCoffee = new UserPreference()
                .setId(2L).setUserId(10L).setTag("咖啡")
                .setWeight(BigDecimal.valueOf(0.8))
                .setSource(UserPreferenceService.SOURCE_BEHAVIOR_WEAK)
                .setUpdatedAt(now);
        UserPreference explicitNoSpicy = new UserPreference()
                .setId(3L).setUserId(10L).setTag("不吃辣")
                .setWeight(BigDecimal.valueOf(0.8))
                .setSource(UserPreferenceService.SOURCE_EXPLICIT)
                .setUpdatedAt(now);
        UserPreference lowWeight = new UserPreference()
                .setId(4L).setUserId(10L).setTag("冷门标签")
                .setWeight(BigDecimal.valueOf(0.02))
                .setSource(UserPreferenceService.SOURCE_BEHAVIOR_WEAK)
                .setUpdatedAt(now);

        List<UserPreference> ranked = UserPreferenceService.rankAndFilter(
                Arrays.asList(weakHotpot, weakCoffee, explicitNoSpicy, lowWeight), now, 0.05);

        assertEquals(2, ranked.size());
        assertEquals("不吃辣", ranked.get(0).getTag());
        assertEquals("咖啡", ranked.get(1).getTag());
    }

    @Test
    void applyBehaviorInsertsAndNormalizesAndEvictsCache() {
        UserBehaviorEvent event = new UserBehaviorEvent(
                UserBehaviorEvent.ORDER, "order", 99L, Arrays.asList("火锅", "13812345678"));
        when(mapper.findByUserAndTag(1L, "火锅")).thenReturn(null);
        UserPreference saved = new UserPreference()
                .setId(100L).setUserId(1L).setTag("火锅")
                .setWeight(BigDecimal.valueOf(1.5))
                .setSource(UserPreferenceService.SOURCE_BEHAVIOR_STRONG)
                .setUpdatedAt(LocalDateTime.now());
        when(mapper.findAllByUser(1L)).thenReturn(Collections.singletonList(saved));

        service.applyBehavior(1L, event);

        // 手机号被过滤，只写“火锅”
        verify(mapper, times(1)).insert(argThat(p -> "火锅".equals(p.getTag())));
        // 超过 1.0 后归一化
        verify(mapper, atLeastOnce()).update(isNull(), any(UpdateWrapper.class));
        verify(redis, atLeastOnce()).delete(UserPreferenceService.CACHE_PREFIX + 1L);
    }

    @Test
    void profileCacheRecordsMissThenHit() throws Exception {
        LocalDateTime now = LocalDateTime.now();
        UserPreference pref = new UserPreference()
                .setId(1L).setUserId(5L).setTag("日料")
                .setCategory("cuisine")
                .setWeight(BigDecimal.valueOf(0.75))
                .setSource(UserPreferenceService.SOURCE_EXPLICIT)
                .setUpdatedAt(now);
        when(valueOps.get(UserPreferenceService.CACHE_PREFIX + 5L)).thenReturn(null);
        when(mapper.findAllByUser(5L)).thenReturn(Collections.singletonList(pref));

        ProfileResponse first = service.getProfile(5L, 8);
        assertEquals(1, first.getTags().size());
        assertEquals("日料", first.getTags().get(0).getTag());
        assertEquals(1L, service.getCacheMisses());
        assertEquals(0L, service.getCacheHits());

        String cachedJson = new ObjectMapper().findAndRegisterModules().writeValueAsString(first);
        when(valueOps.get(UserPreferenceService.CACHE_PREFIX + 5L)).thenReturn(cachedJson);

        ProfileResponse second = service.getProfile(5L, 8);
        assertEquals("日料", second.getTags().get(0).getTag());
        assertEquals(1L, service.getCacheHits());
    }

    @Test
    void decayAllDeletesTagsBelowThresholdAndUpdatesSurviving() {
        LocalDateTime now = LocalDateTime.now();
        UserPreference oldWeak = new UserPreference()
                .setId(1L).setUserId(1L).setTag("旧标签")
                .setWeight(BigDecimal.valueOf(0.06))
                .setUpdatedAt(now.minusDays(30)); // 0.06 * 0.5 = 0.03 < 0.05 -> delete
        UserPreference oldStrong = new UserPreference()
                .setId(2L).setUserId(1L).setTag("强标签")
                .setWeight(BigDecimal.valueOf(0.80))
                .setUpdatedAt(now.minusDays(30)); // 0.80 * 0.5 = 0.40 >= 0.05 -> update
        when(mapper.selectList(null)).thenReturn(Arrays.asList(oldWeak, oldStrong));

        UserPreferenceService.DecaySummary summary = service.decayAll(now);

        assertEquals(2, summary.getScanned());
        assertEquals(1, summary.getUpdated());
        assertEquals(1, summary.getRemoved());
        verify(mapper).deleteById(1L);
        verify(mapper).update(isNull(), any(UpdateWrapper.class));
        verify(redis).delete(UserPreferenceService.CACHE_PREFIX + 1L);
    }

    @Test
    void clearPreferencesDeletesUserRowsAndEvictsCache() {
        when(mapper.deleteByUser(7L)).thenReturn(3);
        int count = service.clearPreferences(7L);
        assertEquals(3, count);
        verify(redis, atLeastOnce()).delete(UserPreferenceService.CACHE_PREFIX + 7L);
    }
}
