package com.hmdp.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmdp.agent.bff.AgentBffService;
import com.hmdp.agent.bff.AgentCallException;
import com.hmdp.agent.bff.AgentStreamEvent;
import com.hmdp.agent.dto.AgentChatRequest;
import com.hmdp.agent.dto.AgentFeedbackRequest;
import com.hmdp.agent.dto.AgentMessageVO;
import com.hmdp.agent.dto.AgentPythonChatRequest;
import com.hmdp.agent.dto.AgentPythonResumeRequest;
import com.hmdp.agent.dto.AgentResumeRequest;
import com.hmdp.agent.dto.AgentSessionVO;
import com.hmdp.dto.Result;
import com.hmdp.dto.UserDTO;
import com.hmdp.entity.AgentSession;
import com.hmdp.entity.UserPreference;
import com.hmdp.internal.audit.AgentAuditService;
import com.hmdp.internal.auth.DelegationTokenService;
import com.hmdp.mq.event.Ulid;
import com.hmdp.mq.support.TraceContext;
import com.hmdp.profile.UserPreferenceService;
import com.hmdp.utils.UserHolder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;

import javax.annotation.Resource;
import javax.validation.Valid;
import java.io.IOException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

/**
 * Agent BFF 对话、确认恢复、配额与隐私接口（M4-13/14 + M6-07/08/10/11）。
 *
 * 信任边界：
 * - /agent/chat 只签发 tools:read + tools:profile，绝不签发 tools:write；
 * - /agent/chat/resume 经 PendingActionService 校验归属、单次有效与有效期后，
 *   仅在 approved=true 时签发 tools:write，保证“未确认的写操作在密码学层面也无法执行”。
 */
@Slf4j
@RestController
@RequestMapping("/agent")
public class AgentChatController {

    private static final long SSE_TIMEOUT_MS = 5 * 60 * 1000L;
    private static final long DEDUPE_TTL_SECONDS = 300L;

    @Resource
    private AgentSessionService sessionService;

    @Resource
    private AgentBffService agentBffService;

    @Resource
    private DelegationTokenService delegationTokenService;

    @Resource
    private AgentQuotaService quotaService;

    @Resource
    private PendingActionService pendingActionService;

    @Resource
    private UserPreferenceService userPreferenceService;

    @Resource
    private AgentAuditService agentAuditService;

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Resource
    private ObjectMapper objectMapper;

    @Resource(name = "agentSseExecutor")
    private Executor agentSseExecutor;

    @Autowired(required = false)
    private AgentMetrics agentMetrics;

    @PostMapping(value = "/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter chat(@Valid @RequestBody AgentChatRequest body) throws IOException {
        UserDTO user = requireUser();
        Long userId = user.getId();
        quotaService.checkRateAndQuota(userId, false);
        if (!agentBffService.isHealthy()) {
            throw new AgentUnavailableException("Agent 服务不可用，请稍后重试");
        }

        AgentSession session = sessionService.ensureSession(userId, body.getSessionId(), body.getMessage());
        String sessionId = session.getSessionId();
        String traceId = TraceContext.currentTraceId();
        String messageId = "m-" + Ulid.next();

        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        DedupeHit duplicate = reserveClientMessage(userId, body.getClientMessageId(), messageId, sessionId);
        if (duplicate != null) {
            sendEvent(emitter, "meta", meta(traceId, duplicate.sessionId, duplicate.messageId));
            sendEvent(emitter, "done", done(duplicate.messageId, null, "duplicate"));
            emitter.complete();
            return emitter;
        }

        String lockToken = quotaService.acquireSessionLock(sessionId, false);
        try {
            sessionService.saveMessage(sessionId, userId, "user", body.getMessage(), null, null, null);
            DelegationTokenService.IssuedToken issued = delegationTokenService.issue(
                    userId, sessionId,
                    Arrays.asList(DelegationTokenService.SCOPE_READ, DelegationTokenService.SCOPE_PROFILE));

            AgentPythonChatRequest request = new AgentPythonChatRequest();
            request.setUserId(userId);
            request.setSessionId(sessionId);
            request.setMessage(body.getMessage());
            request.setTraceId(traceId);
            request.setLocation(body.getLocation());
            request.setClientMessageId(body.getClientMessageId());
            request.setDelegationToken(issued.getToken());

            Flux<AgentStreamEvent> stream = agentBffService.streamChat(userId, sessionId, issued, traceId, request);
            return relaySse("chat", emitter, userId, sessionId, traceId, messageId, lockToken, stream);
        } catch (IOException | RuntimeException e) {
            quotaService.releaseSessionLock(sessionId, lockToken);
            throw e;
        }
    }

    /**
     * 写操作人工确认/拒绝恢复接口（M6-07）。
     *
     * 校验顺序：登录 → 配额(fail-closed) → Python 探活 → 会话归属 → 并发锁(fail-closed)
     * → actionId 归属/有效期/单次消费 → 审计落盘 → 仅 approved=true 签发 tools:write → 恢复图流式返回。
     */
    @PostMapping(value = "/chat/resume", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter resume(@Valid @RequestBody AgentResumeRequest body) throws IOException {
        UserDTO user = requireUser();
        Long userId = user.getId();
        // M6-08：写操作恢复在配额/Redis 不可用时按 fail-closed 拒绝
        quotaService.checkRateAndQuota(userId, true);
        if (!agentBffService.isHealthy()) {
            throw new AgentUnavailableException("Agent 服务不可用，请稍后重试");
        }

        String sessionId = body.getSessionId().trim();
        sessionService.requireOwned(userId, sessionId);
        String lockToken = quotaService.acquireSessionLock(sessionId, true);
        try {
            PendingActionService.PendingAction pending =
                    pendingActionService.consume(body.getActionId(), userId, sessionId);

            String traceId = TraceContext.currentTraceId();
            String messageId = "m-" + Ulid.next();
            Instant confirmedInstant = Instant.now();
            LocalDateTime confirmedAt = LocalDateTime.ofInstant(confirmedInstant, ZoneId.systemDefault());
            boolean approved = Boolean.TRUE.equals(body.getApproved());

            agentAuditService.recordWriteConfirmation(
                    traceId, userId, sessionId, pending.getActionId(),
                    pending.getTool(), pending.getSummary(), approved, confirmedAt);
            if (agentMetrics != null) {
                agentMetrics.recordConfirmStage(approved ? "approved" : "rejected");
            }

            List<String> scopes = approved
                    ? Arrays.asList(DelegationTokenService.SCOPE_READ, DelegationTokenService.SCOPE_WRITE)
                    : Collections.singletonList(DelegationTokenService.SCOPE_READ);
            DelegationTokenService.IssuedToken issued = approved
                    ? delegationTokenService.issueWriteBound(
                            userId, sessionId, scopes,
                            pending.getActionId(), pending.getTool(), pending.getTargetId())
                    : delegationTokenService.issue(userId, sessionId, scopes);

            AgentPythonResumeRequest request = new AgentPythonResumeRequest();
            request.setUserId(userId);
            request.setSessionId(sessionId);
            request.setActionId(pending.getActionId());
            request.setApproved(approved);
            request.setConfirmedAt(confirmedInstant.toString());
            request.setTraceId(traceId);
            request.setDelegationToken(issued.getToken());

            SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
            Flux<AgentStreamEvent> stream = agentBffService.streamResume(userId, sessionId, issued, traceId, request);
            return relaySse("resume", emitter, userId, sessionId, traceId, messageId, lockToken, stream);
        } catch (AgentActionException e) {
            if (agentMetrics != null) {
                agentMetrics.recordConfirmStage(e.getHttpStatus() == 410 ? "expired" : "conflict");
            }
            quotaService.releaseSessionLock(sessionId, lockToken);
            throw e;
        } catch (IOException | RuntimeException e) {
            quotaService.releaseSessionLock(sessionId, lockToken);
            throw e;
        }
    }

    @GetMapping("/sessions")
    public Result listSessions() {
        UserDTO user = requireUser();
        List<AgentSessionVO> items = sessionService.listSessions(user.getId()).stream()
                .map(AgentSessionVO::from).collect(Collectors.toList());
        return Result.ok(items);
    }

    @GetMapping("/sessions/{sessionId}/messages")
    public Result history(@PathVariable("sessionId") String sessionId,
                          @RequestParam(value = "limit", defaultValue = "100") int limit) {
        UserDTO user = requireUser();
        List<AgentMessageVO> items = sessionService.history(user.getId(), sessionId, limit).stream()
                .map(AgentMessageVO::from).collect(Collectors.toList());
        return Result.ok(items);
    }

    /** M6-11：删除会话并同步清理 Python checkpointer、历史消息与锁，写审计。 */
    @DeleteMapping("/sessions/{sessionId}")
    public Result deleteSession(@PathVariable("sessionId") String sessionId) {
        UserDTO user = requireUser();
        Long userId = user.getId();
        sessionService.deleteSession(userId, sessionId);
        quotaService.forceDeleteSessionLock(sessionId);
        boolean checkpointCleared = agentBffService.deleteCheckpoint(
                userId, sessionId, TraceContext.currentTraceId());
        agentAuditService.recordPrivacyAction(
                userId, sessionId, "delete_session", "删除会话及checkpoint:" + sessionId);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("sessionId", sessionId);
        data.put("deleted", true);
        data.put("checkpointCleared", checkpointCleared);
        return Result.ok(data);
    }

    /** M6-11：查看我的偏好标签。 */
    @GetMapping("/preferences")
    public Result listPreferences() {
        UserDTO user = requireUser();
        List<UserPreference> prefs = userPreferenceService.listDetailed(user.getId());
        List<Map<String, Object>> items = prefs.stream().map(pref -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("tag", pref.getTag());
            row.put("category", pref.getCategory());
            row.put("weight", pref.getWeight());
            row.put("source", pref.getSource());
            row.put("evidence", pref.getEvidence());
            row.put("updatedAt", pref.getUpdatedAt());
            return row;
        }).collect(Collectors.toList());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("items", items);
        data.put("total", items.size());
        data.put("cacheHits", userPreferenceService.getCacheHits());
        data.put("cacheMisses", userPreferenceService.getCacheMisses());
        return Result.ok(data);
    }

    /** M6-11：清空用户画像偏好并写审计。 */
    @DeleteMapping("/preferences")
    public Result clearPreferences() {
        UserDTO user = requireUser();
        int deleted = userPreferenceService.clearPreferences(user.getId());
        agentAuditService.recordPrivacyAction(
                user.getId(), null, "clear_preferences", "清空个人画像标签数:" + deleted);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("cleared", true);
        data.put("deletedCount", deleted);
        return Result.ok(data);
    }

    /** M6-08：查看当前用户配额与限流状态。 */
    @GetMapping("/quota")
    public Result quota() {
        UserDTO user = requireUser();
        return Result.ok(quotaService.quotaStatus(user.getId()));
    }

    /** M6-10：保存聊天页回答反馈（赞/踩）。 */
    @PostMapping("/feedback")
    public Result feedback(@Valid @RequestBody AgentFeedbackRequest body) {
        UserDTO user = requireUser();
        sessionService.saveFeedback(
                user.getId(), body.getSessionId(), body.getMessageId(), body.getRating(), body.getComment());
        return Result.ok();
    }

    private SseEmitter relaySse(String endpoint, SseEmitter emitter, Long userId, String sessionId,
                                String traceId, String messageId, String lockToken,
                                Flux<AgentStreamEvent> stream) throws IOException {
        long startedAt = System.currentTimeMillis();
        sendEvent(emitter, "meta", meta(traceId, sessionId, messageId));

        StringBuilder answer = new StringBuilder();
        AtomicBoolean finished = new AtomicBoolean(false);
        AtomicReference<Disposable> upstream = new AtomicReference<>();
        AtomicReference<JsonNode> usageRef = new AtomicReference<>();
        AtomicReference<String> finishReasonRef = new AtomicReference<>("stop");
        AtomicReference<String> sourcesRef = new AtomicReference<>();

        Runnable releaseAll = () -> {
            disposeUpstream(upstream);
            quotaService.releaseSessionLock(sessionId, lockToken);
        };

        Runnable completeSuccess = () -> {
            if (!finished.compareAndSet(false, true)) {
                return;
            }
            releaseAll.run();
            if (agentMetrics != null) {
                agentMetrics.recordChatRequest(endpoint, "ok");
                agentMetrics.recordChatDuration(endpoint, System.currentTimeMillis() - startedAt);
            }
            String content = answer.toString();
            JsonNode usage = usageRef.get();
            String finishReason = finishReasonRef.get();
            String sourcesJson = sourcesRef.get();
            agentSseExecutor.execute(() -> {
                try {
                    Integer tokenIn = usage != null && usage.has("input") ? usage.get("input").asInt() : null;
                    Integer tokenOut = usage != null && usage.has("output") ? usage.get("output").asInt() : null;
                    if (tokenIn != null || tokenOut != null) {
                        int inVal = tokenIn == null ? 0 : tokenIn;
                        int outVal = tokenOut == null ? 0 : tokenOut;
                        quotaService.recordTokenUsage(userId, inVal, outVal);
                        if (agentMetrics != null) {
                            agentMetrics.recordTokens(inVal, outVal);
                        }
                    }
                    if (!content.isEmpty()) {
                        sessionService.saveAssistantMessage(
                                messageId, sessionId, userId, content, sourcesJson, tokenIn, tokenOut);
                    }
                    sendEvent(emitter, "done", done(messageId, usage, finishReason));
                    emitter.complete();
                } catch (IOException e) {
                    emitter.completeWithError(e);
                } catch (RuntimeException e) {
                    log.error("保存助手消息失败 sessionId={} messageId={}", sessionId, messageId, e);
                    emitter.completeWithError(e);
                }
            });
        };

        Runnable completeFailure = () -> {
            if (!finished.compareAndSet(false, true)) {
                return;
            }
            releaseAll.run();
            if (agentMetrics != null) {
                agentMetrics.recordChatRequest(endpoint, "error");
                agentMetrics.recordChatDuration(endpoint, System.currentTimeMillis() - startedAt);
            }
            String content = answer.toString();
            agentSseExecutor.execute(() -> {
                try {
                    if (!content.isEmpty()) {
                        sessionService.saveAssistantMessage(messageId, sessionId, userId, content, null, null);
                    }
                    emitter.complete();
                } catch (RuntimeException e) {
                    log.warn("保存部分回答失败 sessionId={}", sessionId, e);
                    emitter.completeWithError(e);
                }
            });
        };

        Disposable subscription = stream.subscribe(
                event -> handleUpstream(event, userId, sessionId, emitter, answer,
                        usageRef, finishReasonRef, sourcesRef, completeSuccess, completeFailure),
                error -> {
                    AgentCallException mapped = error instanceof AgentCallException
                            ? (AgentCallException) error
                            : new AgentCallException("AGENT_UNAVAILABLE", 503, true,
                            "Agent 调用失败：" + error.getMessage(), error);
                    try {
                        sendEvent(emitter, "error", errorBody(
                                mapped.getCode(), mapped.getMessage(), mapped.isRetryable()));
                    } catch (IOException ignored) {
                        // 客户端已断开
                    }
                    completeFailure.run();
                },
                completeSuccess);
        upstream.set(subscription);

        emitter.onCompletion(releaseAll);
        emitter.onTimeout(() -> {
            releaseAll.run();
            emitter.complete();
        });
        emitter.onError(error -> releaseAll.run());
        return emitter;
    }

    private void handleUpstream(AgentStreamEvent event, Long userId, String sessionId,
                                SseEmitter emitter, StringBuilder answer,
                                AtomicReference<JsonNode> usageRef,
                                AtomicReference<String> finishReasonRef,
                                AtomicReference<String> sourcesRef,
                                Runnable completeSuccess, Runnable completeFailure) {
        if (event.getEvent() == null || event.getData() == null) {
            return;
        }
        try {
            if ("meta".equals(event.getEvent())) {
                // BFF 已先发 meta，避免重复
                return;
            }
            if ("done".equals(event.getEvent())) {
                JsonNode data = objectMapper.readTree(event.getData());
                usageRef.set(data.get("usage"));
                if (data.has("finishReason") && !data.get("finishReason").isNull()) {
                    finishReasonRef.set(data.get("finishReason").asText("stop"));
                }
                completeSuccess.run();
                return;
            }
            if ("error".equals(event.getEvent())) {
                sendEvent(emitter, "error", event.getData());
                completeFailure.run();
                return;
            }
            if ("need_confirm".equals(event.getEvent())) {
                JsonNode data = objectMapper.readTree(event.getData());
                String actionId = data.path("actionId").asText("");
                String tool = data.path("tool").asText("write_action");
                long rawVoucherId = data.path("voucherId").asLong(0L);
                if (rawVoucherId <= 0) {
                    rawVoucherId = data.path("details").path("voucherId").asLong(0L);
                }
                Long targetId = rawVoucherId > 0 ? rawVoucherId : null;
                String summary = data.path("summary").asText("");
                int expiresIn = data.path("expiresIn").asInt(120);
                pendingActionService.register(actionId, userId, sessionId, tool, targetId, summary, expiresIn);
                if (agentMetrics != null) {
                    agentMetrics.recordConfirmStage("shown");
                }
                finishReasonRef.set("need_confirm");
            }
            if ("sources".equals(event.getEvent())) {
                sourcesRef.set(event.getData());
            }
            if ("delta".equals(event.getEvent())) {
                JsonNode data = objectMapper.readTree(event.getData());
                answer.append(data.path("text").asText(""));
            }
            sendEvent(emitter, event.getEvent(), event.getData());
        } catch (AgentUnavailableException e) {
            try {
                sendEvent(emitter, "error", errorBody("AGENT_UNAVAILABLE", e.getMessage(), true));
            } catch (IOException ignored) {
                // ignore
            }
            completeFailure.run();
        } catch (IOException e) {
            completeFailure.run();
            emitter.completeWithError(e);
        }
    }

    private DedupeHit reserveClientMessage(Long userId, String clientMessageId,
                                           String messageId, String sessionId) {
        if (clientMessageId == null || clientMessageId.trim().isEmpty()) {
            return null;
        }
        String key = "agent:chat:dedupe:" + userId + ":" + clientMessageId.trim();
        String value = messageId + "|" + sessionId;
        try {
            Boolean first = stringRedisTemplate.opsForValue()
                    .setIfAbsent(key, value, DEDUPE_TTL_SECONDS, TimeUnit.SECONDS);
            if (Boolean.TRUE.equals(first)) {
                return null;
            }
            String existing = stringRedisTemplate.opsForValue().get(key);
            if (existing == null) {
                return new DedupeHit(messageId, sessionId);
            }
            String[] parts = existing.split("\\|", 2);
            return new DedupeHit(parts[0], parts.length > 1 ? parts[1] : sessionId);
        } catch (RuntimeException e) {
            log.warn("对话去重不可用 userId={}", userId, e);
            return null;
        }
    }

    private UserDTO requireUser() {
        UserDTO user = UserHolder.getUser();
        if (user == null) {
            throw new IllegalStateException("未登录");
        }
        return user;
    }

    private String meta(String traceId, String sessionId, String messageId) throws IOException {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("traceId", traceId);
        meta.put("sessionId", sessionId);
        meta.put("messageId", messageId);
        return objectMapper.writeValueAsString(meta);
    }

    private String done(String messageId, Object usage, String finishReason) throws IOException {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("messageId", messageId);
        if (usage != null) {
            data.put("usage", usage);
        }
        data.put("finishReason", finishReason == null ? "stop" : finishReason);
        return objectMapper.writeValueAsString(data);
    }

    private String errorBody(String code, String message, boolean retryable) throws IOException {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("code", code);
        data.put("message", message);
        data.put("retryable", retryable);
        return objectMapper.writeValueAsString(data);
    }

    private void sendEvent(SseEmitter emitter, String name, String data) throws IOException {
        emitter.send(SseEmitter.event().name(name).data(data));
    }

    private void disposeUpstream(AtomicReference<Disposable> upstream) {
        Disposable disposable = upstream.get();
        if (disposable != null && !disposable.isDisposed()) {
            disposable.dispose();
        }
    }

    private static final class DedupeHit {
        private final String messageId;
        private final String sessionId;

        private DedupeHit(String messageId, String sessionId) {
            this.messageId = messageId;
            this.sessionId = sessionId;
        }
    }
}
