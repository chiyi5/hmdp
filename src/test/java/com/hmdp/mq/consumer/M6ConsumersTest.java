package com.hmdp.mq.consumer;

import com.hmdp.internal.audit.AgentAuditService;
import com.hmdp.mq.event.EventEnvelope;
import com.hmdp.mq.event.EventType;
import com.hmdp.mq.event.payload.AgentAuditEvent;
import com.hmdp.mq.event.payload.UserBehaviorEvent;
import com.hmdp.profile.UserPreferenceService;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.Collections;
import java.util.concurrent.TimeUnit;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class M6ConsumersTest {

    @SuppressWarnings("unchecked")
    @Test
    void behaviorConsumerUpdatesProfileAndShopHeat() {
        UserPreferenceService prefService = Mockito.mock(UserPreferenceService.class);
        StringRedisTemplate redis = Mockito.mock(StringRedisTemplate.class);
        ZSetOperations<String, String> zset = Mockito.mock(ZSetOperations.class);
        when(redis.opsForZSet()).thenReturn(zset);

        BehaviorConsumer consumer = new BehaviorConsumer();
        ReflectionTestUtils.setField(consumer, "preferenceService", prefService);
        ReflectionTestUtils.setField(consumer, "stringRedisTemplate", redis);

        UserBehaviorEvent payload = new UserBehaviorEvent(
                UserBehaviorEvent.ORDER, "order", 88L, Collections.singletonList("火锅"), 12L, 1L);
        EventEnvelope<UserBehaviorEvent> envelope = EventEnvelope.of(
                EventType.USER_BEHAVIOR, "hmdp-order-consumer", 101L, payload, "tr-beh-1");

        consumer.handle(envelope, new ConsumeContext(
                "hmdp-profile-consumer", "msg-1", "hmdp-user-behavior", "ORDER", 0, "tr-beh-1", System.currentTimeMillis()));

        verify(prefService).applyBehavior(101L, payload);
        verify(zset).incrementScore("shop:heat:1", "12", 10.0);
        verify(redis).expire("shop:heat:1", 7, TimeUnit.DAYS);
    }

    @Test
    void auditConsumerArchivesWriteEvent() {
        AgentAuditService auditService = Mockito.mock(AgentAuditService.class);
        AuditConsumer consumer = new AuditConsumer();
        ReflectionTestUtils.setField(consumer, "auditService", auditService);

        LocalDateTime confirmedAt = LocalDateTime.now();
        AgentAuditEvent payload = new AgentAuditEvent(
                "tr-aud-1", 101L, "s-1", "claim_voucher", "POST",
                "/internal/agent/vouchers/1/claim", "voucherId=1",
                "OK", 200, 35, "act-999", confirmedAt, true, true, "确认领券");
        EventEnvelope<AgentAuditEvent> envelope = EventEnvelope.of(
                EventType.AGENT_AUDIT, "hmdp-internal-api", 101L, payload, "tr-aud-1");

        consumer.handle(envelope, new ConsumeContext(
                "hmdp-audit-consumer", "msg-2", "hmdp-agent-audit", "CHAT", 0, "tr-aud-1", System.currentTimeMillis()));

        verify(auditService).upsertWriteAudit(
                eq("tr-aud-1"), eq(101L), eq("s-1"), eq("act-999"), eq("claim_voucher"),
                eq("确认领券"), eq(true), eq(confirmedAt), eq("OK"), eq(200), eq(35));
    }
}
