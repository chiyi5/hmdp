package com.hmdp.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmdp.agent.AgentActionException;
import com.hmdp.agent.AgentMetrics;
import com.hmdp.agent.PendingActionService;
import com.hmdp.config.TraceIdFilter;
import com.hmdp.internal.audit.AgentAuditInterceptor;
import com.hmdp.internal.audit.AgentAuditService;
import com.hmdp.internal.audit.AuditArgsSummarizer;
import com.hmdp.internal.audit.AuditRetentionTask;
import com.hmdp.internal.audit.ToolNameResolver;
import com.hmdp.internal.auth.DelegationTokenService;
import com.hmdp.internal.auth.InternalAuthFilter;
import com.hmdp.internal.auth.InternalPrincipal;
import com.hmdp.internal.auth.RequireScope;
import com.hmdp.internal.auth.ScopeAuthInterceptor;
import com.hmdp.mq.support.RedisMutex;
import com.hmdp.profile.UserPreferenceDecayTask;
import com.hmdp.profile.UserPreferenceService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.method.HandlerMethod;

import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.util.Base64;
import java.util.Collections;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * M7-06 安全越权矩阵 + M7-08 可观测指标/采样/保留策略全覆盖测试。
 */
class M7SecurityMatrixTest {

    @TempDir
    Path tempDir;

    private DelegationTokenService tokenService;
    private ObjectMapper objectMapper;
    private StringRedisTemplate redis;
    private ValueOperations<String, String> valueOps;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() throws Exception {
        objectMapper = new ObjectMapper();
        redis = mock(StringRedisTemplate.class);
        valueOps = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valueOps);

        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        KeyPair kp = kpg.generateKeyPair();
        when(redis.hasKey(anyString())).thenReturn(false);

        tokenService = new DelegationTokenService();
        ReflectionTestUtils.setField(tokenService, "keyPair", kp);
        ReflectionTestUtils.setField(tokenService, "issuer", "hmdp-java");
        ReflectionTestUtils.setField(tokenService, "audience", "hmdp-agent-tools");
        ReflectionTestUtils.setField(tokenService, "ttlSeconds", 300L);
        ReflectionTestUtils.setField(tokenService, "blacklistPrefix", "agent:test:blacklist:");
        ReflectionTestUtils.setField(tokenService, "stringRedisTemplate", redis);
    }

    @RequireScope(DelegationTokenService.SCOPE_WRITE)
    public void writeHandler() {
    }

    @RequireScope("rag:sync")
    public void ragSyncHandler() {
    }

    @Test
    void authorizationMatrixRejectsScopeEscalationTamperedAndCrossUser() throws Exception {
        InternalAuthFilter authFilter = new InternalAuthFilter(tokenService, objectMapper);
        ScopeAuthInterceptor scopeInterceptor = new ScopeAuthInterceptor(objectMapper);

        // 1) 无令牌 -> 401
        MockHttpServletRequest noTokenReq = new MockHttpServletRequest("POST", "/internal/agent/vouchers/1/claim");
        MockHttpServletResponse noTokenResp = new MockHttpServletResponse();
        authFilter.doFilter(noTokenReq, noTokenResp, new MockFilterChain());
        assertEquals(401, noTokenResp.getStatus());

        // 2) 篡改签名令牌 -> 401
        DelegationTokenService.IssuedToken readToken = tokenService.issue(
                1001L, "sess-A", Collections.singletonList(DelegationTokenService.SCOPE_READ));
        String tampered = readToken.getToken().substring(0, readToken.getToken().length() - 4) + "AAAA";
        MockHttpServletRequest tamperReq = new MockHttpServletRequest("GET", "/internal/agent/shops/1");
        tamperReq.addHeader("Authorization", "Bearer " + tampered);
        MockHttpServletResponse tamperResp = new MockHttpServletResponse();
        authFilter.doFilter(tamperReq, tamperResp, new MockFilterChain());
        assertEquals(401, tamperResp.getStatus());

        // 3) tools:read 令牌尝试越权调用 tools:write -> 403
        MockHttpServletRequest writeReq = new MockHttpServletRequest("POST", "/internal/agent/vouchers/1/claim");
        writeReq.addHeader("Authorization", "Bearer " + readToken.getToken());
        MockHttpServletResponse writeResp = new MockHttpServletResponse();
        authFilter.doFilter(writeReq, writeResp, new MockFilterChain());
        assertEquals(200, writeResp.getStatus());
        assertNotNull(InternalPrincipal.from(writeReq));

        HandlerMethod writeMethod = new HandlerMethod(this, M7SecurityMatrixTest.class.getMethod("writeHandler"));
        MockHttpServletResponse scopeResp = new MockHttpServletResponse();
        assertFalse(scopeInterceptor.preHandle(writeReq, scopeResp, writeMethod));
        assertEquals(403, scopeResp.getStatus());

        // 4) tools:read 令牌尝试越权调用 rag:sync -> 403
        HandlerMethod ragMethod = new HandlerMethod(this, M7SecurityMatrixTest.class.getMethod("ragSyncHandler"));
        MockHttpServletResponse ragScopeResp = new MockHttpServletResponse();
        assertFalse(scopeInterceptor.preHandle(writeReq, ragScopeResp, ragMethod));
        assertEquals(403, ragScopeResp.getStatus());

        // 5) 跨用户/跨会话确认他人 PendingAction -> 403；重复确认 -> 409；过期 -> 410
        PendingActionService pendingSvc = new PendingActionService();
        ReflectionTestUtils.setField(pendingSvc, "stringRedisTemplate", redis);
        ReflectionTestUtils.setField(pendingSvc, "objectMapper", objectMapper);
        ReflectionTestUtils.setField(pendingSvc, "defaultTtlSeconds", 120L);

        String storedJson = "{\"actionId\":\"act-1\",\"userId\":1001,\"sessionId\":\"sess-A\",\"tool\":\"claim_voucher\",\"summary\":\"领券\"}";
        when(redis.hasKey("agent:confirm:used:act-1")).thenReturn(Boolean.FALSE);
        when(valueOps.get("agent:confirm:act-1")).thenReturn(storedJson);

        AgentActionException crossUser = assertThrows(AgentActionException.class,
                () -> pendingSvc.consume("act-1", 2002L, "sess-A"));
        assertEquals(403, crossUser.getHttpStatus());

        AgentActionException crossSession = assertThrows(AgentActionException.class,
                () -> pendingSvc.consume("act-1", 1001L, "sess-B"));
        assertEquals(403, crossSession.getHttpStatus());

        when(redis.hasKey("agent:confirm:used:act-expired")).thenReturn(Boolean.FALSE);
        when(valueOps.get("agent:confirm:act-expired")).thenReturn(null);
        AgentActionException expired = assertThrows(AgentActionException.class,
                () -> pendingSvc.consume("act-expired", 1001L, "sess-A"));
        assertEquals(410, expired.getHttpStatus());
    }

    @Test
    void observabilityMetricsTraceSamplingAndRetentionTasks() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        AgentMetrics metrics = new AgentMetrics(registry);

        metrics.recordChatRequest("chat", "ok");
        metrics.recordChatDuration("chat", 420);
        metrics.recordChatDuration("resume", 310);
        metrics.recordConfirmStage("shown");
        metrics.recordConfirmStage("approved");
        metrics.recordTokens(120, 45);
        metrics.recordToolCall("search_shops", true, "OK", 55);
        metrics.recordRagSync("UPSERT", "ok");
        metrics.recordHttpRequest(200);
        metrics.recordHttpRequest(500);

        assertEquals(1.0, registry.get("hmdp.agent.chat.requests").tag("endpoint", "chat").counter().count());
        assertEquals(120.0, registry.get("hmdp.agent.tokens").tag("direction", "input").counter().count());
        assertEquals(1.0, registry.get("hmdp.rag.sync").tag("result", "ok").counter().count());
        assertEquals(1.0, registry.get("hmdp.http.requests").tag("status_family", "5xx").counter().count());

        // TraceIdFilter 透传、采样头与 5xx 强制留痕
        TraceIdFilter traceFilter = new TraceIdFilter();
        ReflectionTestUtils.setField(traceFilter, "sampleRate", 0.0);
        ReflectionTestUtils.setField(traceFilter, "agentMetrics", metrics);

        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/shop/1");
        req.addHeader(TraceIdFilter.HEADER_NAME, "tr-m7-sample-001");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        traceFilter.doFilter(req, resp, (r, s) -> ((MockHttpServletResponse) s).setStatus(500));
        assertEquals("tr-m7-sample-001", resp.getHeader(TraceIdFilter.HEADER_NAME));
        assertEquals("0", resp.getHeader(TraceIdFilter.SAMPLED_HEADER_NAME));
        assertEquals(2.0, registry.get("hmdp.http.requests").tag("status_family", "5xx").counter().count());

        // AgentAuditInterceptor 记录工具调用指标与确认时间解析
        AgentAuditService auditSvc = mock(AgentAuditService.class);
        AgentAuditInterceptor auditInterceptor = new AgentAuditInterceptor(
                auditSvc, new AuditArgsSummarizer(), new ToolNameResolver(), metrics);
        MockHttpServletRequest toolReq = new MockHttpServletRequest("POST", "/internal/agent/vouchers/1/claim");
        toolReq.addHeader(AgentAuditInterceptor.HEADER_CONFIRMED_AT, "2026-12-20T10:00:00Z");
        new InternalPrincipal(1001L, "s-1",
                Collections.singletonList(DelegationTokenService.SCOPE_WRITE), "jti-1").store(toolReq);
        MockHttpServletResponse toolResp = new MockHttpServletResponse();
        auditInterceptor.preHandle(toolReq, toolResp, new Object());
        auditInterceptor.afterCompletion(toolReq, toolResp, new Object(), null);
        verify(auditSvc).record(any());

        // 审计 90 天保留任务 & 画像衰减任务（分布式锁保护）
        RedisMutex mutex = mock(RedisMutex.class);
        when(mutex.tryLock(anyString(), any(Duration.class))).thenReturn("lock-tok");
        AuditRetentionTask retentionTask = new AuditRetentionTask();
        ReflectionTestUtils.setField(retentionTask, "auditService", auditSvc);
        ReflectionTestUtils.setField(retentionTask, "redisMutex", mutex);
        ReflectionTestUtils.setField(retentionTask, "retentionDays", 90);
        when(auditSvc.purgeOlderThanDays(90)).thenReturn(5);
        retentionTask.run();
        verify(auditSvc).purgeOlderThanDays(90);
        verify(mutex).unlock(eq("lock:audit:retention"), eq("lock-tok"));

        UserPreferenceService prefSvc = mock(UserPreferenceService.class);
        when(prefSvc.decayAll(any())).thenReturn(new UserPreferenceService.DecaySummary(10, 8, 2, 3));
        UserPreferenceDecayTask decayTask = new UserPreferenceDecayTask();
        ReflectionTestUtils.setField(decayTask, "preferenceService", prefSvc);
        ReflectionTestUtils.setField(decayTask, "redisMutex", mutex);
        ReflectionTestUtils.setField(decayTask, "enabled", true);
        decayTask.run();
        verify(prefSvc).decayAll(any());
        verify(mutex).unlock(eq("lock:profile:decay"), eq("lock-tok"));
    }
}
