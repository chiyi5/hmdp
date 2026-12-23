package com.hmdp.internal.write;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmdp.internal.api.InternalApiException;
import com.hmdp.internal.api.InternalErrorCode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AgentIdempotencyServiceTest {

    private StringRedisTemplate redis;
    private ValueOperations<String, String> ops;
    private AgentIdempotencyService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        redis = mock(StringRedisTemplate.class);
        ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        service = new AgentIdempotencyService();
        ReflectionTestUtils.setField(service, "stringRedisTemplate", redis);
        ReflectionTestUtils.setField(service, "objectMapper", new ObjectMapper());
        ReflectionTestUtils.setField(service, "ttlSeconds", 86400L);
        ReflectionTestUtils.setField(service, "lockTtlSeconds", 60L);
    }

    @Test
    void lockUsesSetIfAbsentWithShortTtl() {
        when(ops.setIfAbsent(anyString(), anyString(), eq(60L), eq(TimeUnit.SECONDS))).thenReturn(true);
        assertTrue(service.lock("seckill_voucher", 1L, "act-123456"));
        verify(ops).setIfAbsent("agent:idem:seckill_voucher:1:act-123456",
                "{\"state\":\"PROCESSING\"}", 60L, TimeUnit.SECONDS);
    }

    @Test
    void processingMarkerConflicts() {
        when(ops.get(anyString())).thenReturn("{\"state\":\"PROCESSING\"}");
        InternalApiException error = assertThrows(InternalApiException.class,
                () -> service.find("claim_voucher", 1L, "act-123456"));
        assertEquals(InternalErrorCode.ACTION_CONFLICT, error.getCode());
    }

    @Test
    void completedResponseIsReplayed() throws Exception {
        String json = new ObjectMapper().writeValueAsString(
                new AgentIdempotencyService.StoredResponse(202, "OK", "queued", "r-1"));
        when(ops.get(anyString())).thenReturn(json);

        Optional<AgentIdempotencyService.StoredResponse> stored =
                service.find("seckill_voucher", 1L, "act-123456");
        assertTrue(stored.isPresent());
        assertEquals(202, stored.get().getHttpStatus());
        assertEquals("r-1", stored.get().getData());
    }

    @Test
    void redisFailureFailsClosed() {
        when(ops.get(anyString())).thenThrow(new RedisConnectionFailureException("down"));
        InternalApiException error = assertThrows(InternalApiException.class,
                () -> service.find("claim_voucher", 1L, "act-123456"));
        assertEquals(InternalErrorCode.AGENT_UNAVAILABLE, error.getCode());
    }

    @Test
    void releaseDeletesKey() {
        service.release("claim_voucher", 1L, "act-123456");
        verify(redis).delete("agent:idem:claim_voucher:1:act-123456");
    }
}
