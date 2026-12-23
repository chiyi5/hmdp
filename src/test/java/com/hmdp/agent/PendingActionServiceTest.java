package com.hmdp.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PendingActionServiceTest {

    private StringRedisTemplate redis;
    private ValueOperations<String, String> valueOps;
    private ObjectMapper mapper;
    private PendingActionService service;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        redis = Mockito.mock(StringRedisTemplate.class);
        valueOps = Mockito.mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valueOps);
        mapper = new ObjectMapper().findAndRegisterModules();

        service = new PendingActionService();
        ReflectionTestUtils.setField(service, "stringRedisTemplate", redis);
        ReflectionTestUtils.setField(service, "objectMapper", mapper);
    }

    @Test
    void registerAndConsumeOnceThenRejectDuplicate() throws Exception {
        PendingActionService.PendingAction stored = new PendingActionService.PendingAction(
                "act-001", 10L, "s-1", "claim_voucher", "领取满100减30", LocalDateTime.now());
        String json = mapper.writeValueAsString(stored);

        when(redis.hasKey("agent:confirm:used:act-001")).thenReturn(Boolean.FALSE, Boolean.TRUE);
        when(valueOps.get("agent:confirm:act-001")).thenReturn(json);
        when(valueOps.setIfAbsent(eq("agent:confirm:used:act-001"), anyString(), eq(24L), eq(TimeUnit.HOURS)))
                .thenReturn(Boolean.TRUE);

        PendingActionService.PendingAction consumed = service.consume("act-001", 10L, "s-1");
        assertEquals("claim_voucher", consumed.getTool());
        verify(redis).delete("agent:confirm:act-001");

        AgentActionException dup = assertThrows(AgentActionException.class,
                () -> service.consume("act-001", 10L, "s-1"));
        assertEquals(409, dup.getHttpStatus());
        assertEquals("ACTION_CONFLICT", dup.getCode());
    }

    @Test
    void missingActionReturns410Expired() {
        when(redis.hasKey("agent:confirm:used:act-old")).thenReturn(Boolean.FALSE);
        when(valueOps.get("agent:confirm:act-old")).thenReturn(null);

        AgentActionException expired = assertThrows(AgentActionException.class,
                () -> service.consume("act-old", 10L, "s-1"));
        assertEquals(410, expired.getHttpStatus());
        assertEquals("ACTION_EXPIRED", expired.getCode());
    }

    @Test
    void crossUserOrSessionReturns403Forbidden() throws Exception {
        PendingActionService.PendingAction stored = new PendingActionService.PendingAction(
                "act-002", 10L, "s-1", "seckill_voucher", "秒杀券", LocalDateTime.now());
        when(redis.hasKey("agent:confirm:used:act-002")).thenReturn(Boolean.FALSE);
        when(valueOps.get("agent:confirm:act-002")).thenReturn(mapper.writeValueAsString(stored));

        AgentActionException wrongUser = assertThrows(AgentActionException.class,
                () -> service.consume("act-002", 99L, "s-1"));
        assertEquals(403, wrongUser.getHttpStatus());

        AgentActionException wrongSession = assertThrows(AgentActionException.class,
                () -> service.consume("act-002", 10L, "s-other"));
        assertEquals(403, wrongSession.getHttpStatus());
    }

    @Test
    void redisDownIsFailClosed() {
        when(redis.hasKey(anyString())).thenThrow(new RedisConnectionFailureException("down"));
        assertThrows(AgentUnavailableException.class, () -> service.consume("act-003", 10L, "s-1"));
    }
}
