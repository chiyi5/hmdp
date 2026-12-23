package com.hmdp.agent;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDate;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AgentQuotaServiceTest {

    private StringRedisTemplate redis;
    private ValueOperations<String, String> valueOps;
    private AgentQuotaService service;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        redis = Mockito.mock(StringRedisTemplate.class);
        valueOps = Mockito.mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valueOps);

        service = new AgentQuotaService();
        ReflectionTestUtils.setField(service, "stringRedisTemplate", redis);
        ReflectionTestUtils.setField(service, "rateLimitPerMinute", 20);
        ReflectionTestUtils.setField(service, "dailyTokenQuota", 200_000L);
        ReflectionTestUtils.setField(service, "sessionLockTtlSeconds", 120L);
    }

    @Test
    void rateLimitBlocks21stRequestInSameMinute() {
        when(valueOps.increment(anyString())).thenReturn(20L, 21L);
        assertDoesNotThrow(() -> service.enforceRateLimit(1L, false));
        assertThrows(AgentRateLimitException.class, () -> service.enforceRateLimit(1L, false));
    }

    @Test
    void dailyTokenQuotaBlocksWhenExceeded() {
        String key = AgentQuotaService.quotaKey(2L, LocalDate.now());
        when(valueOps.get(key)).thenReturn("200000");
        assertThrows(AgentQuotaExceededException.class, () -> service.enforceDailyQuota(2L, false));
    }

    @Test
    void sessionConcurrencyLockRejectsParallelRequest() {
        when(valueOps.setIfAbsent(eq(AgentQuotaService.sessionLockKey("s-1")), anyString(), eq(120L), eq(TimeUnit.SECONDS)))
                .thenReturn(Boolean.TRUE, Boolean.FALSE);

        String token = service.acquireSessionLock("s-1", false);
        assertNotNull(token);
        assertThrows(AgentRateLimitException.class, () -> service.acquireSessionLock("s-1", false));
    }

    @Test
    void writeModeIsFailClosedWhenRedisUnavailable() {
        when(valueOps.increment(anyString())).thenThrow(new RedisConnectionFailureException("down"));
        assertThrows(AgentUnavailableException.class, () -> service.checkRateAndQuota(3L, true));

        // 读对话模式降级放行
        when(valueOps.get(anyString())).thenThrow(new RedisConnectionFailureException("down"));
        assertDoesNotThrow(() -> service.checkRateAndQuota(3L, false));
    }

    @Test
    void recordTokenUsageIncrementsDailyKey() {
        String key = AgentQuotaService.quotaKey(9L, LocalDate.now());
        when(valueOps.increment(key, 1500L)).thenReturn(1500L);
        service.recordTokenUsage(9L, 1000, 500);
        verify(valueOps).increment(key, 1500L);
        verify(redis).expire(key, 26, TimeUnit.HOURS);
    }
}
