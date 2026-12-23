package com.hmdp.internal.audit;

import com.hmdp.agent.AgentMetrics;
import com.hmdp.entity.AgentToolAudit;
import com.hmdp.internal.auth.InternalPrincipal;
import com.hmdp.mq.support.TraceContext;
import org.springframework.web.servlet.HandlerInterceptor;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;

/**
 * 工具审计拦截器（M3-07 / M6-09）。
 *
 * 顺序在 scope 校验之前注册，确保“被 scope 拒绝的调用”也会落审计。
 * M6-09 补齐写操作标记与用户确认时间（X-Action-Confirmed-At）。
 */
public class AgentAuditInterceptor implements HandlerInterceptor {

    public static final String HEADER_CONFIRMED_AT = "X-Action-Confirmed-At";
    private static final String START_ATTR = AgentAuditInterceptor.class.getName() + ".start";

    private final AgentAuditService auditService;
    private final AuditArgsSummarizer summarizer;
    private final ToolNameResolver toolNameResolver;
    private final AgentMetrics agentMetrics;

    public AgentAuditInterceptor(AgentAuditService auditService,
                                 AuditArgsSummarizer summarizer,
                                 ToolNameResolver toolNameResolver) {
        this(auditService, summarizer, toolNameResolver, null);
    }

    public AgentAuditInterceptor(AgentAuditService auditService,
                                 AuditArgsSummarizer summarizer,
                                 ToolNameResolver toolNameResolver,
                                 AgentMetrics agentMetrics) {
        this.auditService = auditService;
        this.summarizer = summarizer;
        this.toolNameResolver = toolNameResolver;
        this.agentMetrics = agentMetrics;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        request.setAttribute(START_ATTR, System.currentTimeMillis());
        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response,
                                Object handler, Exception ex) {
        InternalPrincipal principal = InternalPrincipal.from(request);
        if (principal == null) {
            // 鉴权在 filter 阶段失败的请求不会进入这里；能到这里说明身份可用
            return;
        }
        Object start = request.getAttribute(START_ATTR);
        long latency = start instanceof Long ? System.currentTimeMillis() - (Long) start : -1;
        String resultCode = request.getAttribute(AuditAttributes.RESULT_CODE) instanceof String
                ? (String) request.getAttribute(AuditAttributes.RESULT_CODE) : null;
        if (resultCode == null) {
            resultCode = response.getStatus() < 400 ? "OK" : "HTTP_" + response.getStatus();
        }
        String tool = toolNameResolver.resolve(request.getRequestURI(), request.getMethod());
        boolean isWrite = AgentAuditService.isWriteTool(tool);
        LocalDateTime confirmedAt = parseConfirmedAt(request.getHeader(HEADER_CONFIRMED_AT));

        AgentToolAudit audit = new AgentToolAudit()
                .setTraceId(TraceContext.currentTraceId())
                .setUserId(principal.getUserId())
                .setSessionId(principal.getSessionId())
                .setTool(tool)
                .setHttpMethod(request.getMethod())
                .setPath(request.getRequestURI())
                .setArgsSummary(summarizer.summarize(request))
                .setResultCode(resultCode)
                .setHttpStatus(response.getStatus())
                .setLatencyMs((int) Math.max(0, latency))
                .setActionId(request.getAttribute(AuditAttributes.ACTION_ID) instanceof String
                        ? (String) request.getAttribute(AuditAttributes.ACTION_ID) : null)
                .setConfirmedAt(confirmedAt)
                .setIsWrite(isWrite ? 1 : 0);
        auditService.record(audit);
        if (agentMetrics != null) {
            boolean ok = response.getStatus() < 400 && ex == null && "OK".equals(resultCode);
            agentMetrics.recordToolCall(tool, ok, resultCode, Math.max(0L, latency));
        }
    }

    static LocalDateTime parseConfirmedAt(String header) {
        if (header == null || header.trim().isEmpty()) {
            return null;
        }
        String value = header.trim();
        try {
            return LocalDateTime.ofInstant(Instant.parse(value), ZoneId.systemDefault());
        } catch (DateTimeParseException ignored) {
            try {
                return LocalDateTime.parse(value);
            } catch (DateTimeParseException ignoredAgain) {
                return null;
            }
        }
    }
}
