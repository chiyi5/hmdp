package com.hmdp.internal.audit;

import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.hmdp.entity.AgentToolAudit;
import com.hmdp.entity.AgentWriteAudit;
import com.hmdp.mapper.AgentToolAuditMapper;
import com.hmdp.mapper.AgentWriteAuditMapper;
import com.hmdp.mq.constant.MqConstants;
import com.hmdp.mq.event.EventEnvelope;
import com.hmdp.mq.event.EventType;
import com.hmdp.mq.event.Ulid;
import com.hmdp.mq.event.payload.AgentAuditEvent;
import com.hmdp.mq.producer.MessageProducer;
import com.hmdp.mq.support.TraceContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * 工具与写操作审计（M3-07 / M6-09 / M6-11）：
 * - 每次内部工具调用先落 tb_agent_tool_audit，写操作同步落 tb_agent_write_audit，再异步发 AGENT_AUDIT；
 * - 确认/拒绝与隐私清理（清空偏好、删除会话）同样记录审计与发送 AGENT_AUDIT；
 * - 落库失败与 MQ 失败均不阻断主流程。
 */
@Slf4j
@Service
public class AgentAuditService {

    private static final Set<String> WRITE_TOOLS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "claim_voucher", "seckill_voucher", "update_preference", "clear_preferences", "delete_session"
    )));

    @Resource
    private AgentToolAuditMapper auditMapper;

    @Resource
    private AgentWriteAuditMapper writeAuditMapper;

    @Resource
    private MessageProducer producer;

    public static boolean isWriteTool(String tool) {
        return tool != null && WRITE_TOOLS.contains(tool);
    }

    public void record(AgentToolAudit audit) {
        audit.setCreatedAt(LocalDateTime.now());
        boolean writeOp = Integer.valueOf(1).equals(audit.getIsWrite()) || isWriteTool(audit.getTool());
        audit.setIsWrite(writeOp ? 1 : 0);
        try {
            auditMapper.insert(audit);
        } catch (RuntimeException e) {
            log.error("工具审计落库失败 traceId={} tool={}", audit.getTraceId(), audit.getTool(), e);
        }
        if (writeOp && audit.getActionId() != null && !audit.getActionId().isEmpty()) {
            upsertWriteAudit(
                    audit.getTraceId(), audit.getUserId(), audit.getSessionId(), audit.getActionId(),
                    audit.getTool(), audit.getArgsSummary(), true, audit.getConfirmedAt(),
                    audit.getResultCode(), audit.getHttpStatus(), audit.getLatencyMs());
        }
        publish(audit, writeOp, true, audit.getArgsSummary());
    }

    /** 记录写操作用户确认或拒绝（M6-07 / M6-09），确保拒绝也能按 traceId 还原。 */
    public void recordWriteConfirmation(String traceId, Long userId, String sessionId,
                                        String actionId, String tool, String summary,
                                        boolean approved, LocalDateTime confirmedAt) {
        String effectiveTraceId = traceId == null || traceId.isEmpty() ? TraceContext.currentTraceId() : traceId;
        String safeSummary = maskSensitive(summary);
        String resultCode = approved ? "CONFIRMED" : "REJECTED";
        upsertWriteAudit(effectiveTraceId, userId, sessionId, actionId, tool,
                safeSummary, approved, confirmedAt, resultCode, 200, 0);

        AgentToolAudit audit = new AgentToolAudit()
                .setTraceId(effectiveTraceId)
                .setUserId(userId)
                .setSessionId(sessionId)
                .setTool(tool == null ? "write_confirm" : tool)
                .setHttpMethod("POST")
                .setPath("/agent/chat/resume")
                .setArgsSummary(safeSummary)
                .setResultCode(resultCode)
                .setHttpStatus(200)
                .setLatencyMs(0)
                .setActionId(actionId)
                .setConfirmedAt(confirmedAt)
                .setIsWrite(1);
        publish(audit, true, approved, safeSummary);
    }

    /** 记录隐私清理操作（清空偏好 / 删除会话，M6-11）。 */
    public void recordPrivacyAction(Long userId, String sessionId, String actionTool, String summary) {
        String traceId = TraceContext.currentTraceId();
        String actionId = "priv-" + Ulid.next();
        LocalDateTime now = LocalDateTime.now();
        String safeSummary = maskSensitive(summary);

        AgentToolAudit audit = new AgentToolAudit()
                .setTraceId(traceId)
                .setUserId(userId)
                .setSessionId(sessionId)
                .setTool(actionTool)
                .setHttpMethod("DELETE")
                .setPath("/agent/" + ("delete_session".equals(actionTool) ? "sessions/" + sessionId : "preferences"))
                .setArgsSummary(safeSummary)
                .setResultCode("OK")
                .setHttpStatus(200)
                .setLatencyMs(0)
                .setActionId(actionId)
                .setConfirmedAt(now)
                .setIsWrite(1)
                .setCreatedAt(now);
        try {
            auditMapper.insert(audit);
        } catch (RuntimeException e) {
            log.error("隐私审计落库失败 traceId={} tool={}", traceId, actionTool, e);
        }
        upsertWriteAudit(traceId, userId, sessionId, actionId, actionTool,
                safeSummary, true, now, "OK", 200, 0);
        publish(audit, true, true, safeSummary);
    }

    /** 幂等写入/更新写操作审计表；供同步路径与 AuditConsumer 共同复用。 */
    public void upsertWriteAudit(String traceId, Long userId, String sessionId, String actionId,
                                 String tool, String summary, boolean approved, LocalDateTime confirmedAt,
                                 String resultCode, Integer httpStatus, Integer latencyMs) {
        if (writeAuditMapper == null || actionId == null || actionId.isEmpty() || tool == null) {
            return;
        }
        String safeSummary = maskSensitive(summary);
        try {
            AgentWriteAudit existing = writeAuditMapper.findByActionAndTool(actionId, tool);
            if (existing == null) {
                AgentWriteAudit row = new AgentWriteAudit()
                        .setTraceId(traceId == null ? "" : traceId)
                        .setUserId(userId == null ? 0L : userId)
                        .setSessionId(sessionId)
                        .setActionId(actionId)
                        .setTool(tool)
                        .setSummary(safeSummary)
                        .setApproved(approved ? 1 : 0)
                        .setConfirmedAt(confirmedAt)
                        .setResultCode(resultCode)
                        .setHttpStatus(httpStatus)
                        .setLatencyMs(latencyMs)
                        .setCreatedAt(LocalDateTime.now());
                try {
                    writeAuditMapper.insert(row);
                    return;
                } catch (DuplicateKeyException ignored) {
                    existing = writeAuditMapper.findByActionAndTool(actionId, tool);
                    if (existing == null) {
                        return;
                    }
                }
            }
            UpdateWrapper<AgentWriteAudit> update = new UpdateWrapper<AgentWriteAudit>()
                    .eq("id", existing.getId());
            if (traceId != null && !traceId.isEmpty()) {
                update.set("trace_id", traceId);
            }
            if (resultCode != null && !resultCode.isEmpty() && !"CONFIRMED".equals(resultCode)) {
                update.set("result_code", resultCode);
            } else if (existing.getResultCode() == null) {
                update.set("result_code", resultCode);
            }
            if (httpStatus != null) {
                update.set("http_status", httpStatus);
            }
            if (latencyMs != null && latencyMs > 0) {
                update.set("latency_ms", latencyMs);
            }
            if (confirmedAt != null && existing.getConfirmedAt() == null) {
                update.set("confirmed_at", confirmedAt);
            }
            if (safeSummary != null && !safeSummary.isEmpty() && existing.getSummary() == null) {
                update.set("summary", safeSummary);
            }
            writeAuditMapper.update(null, update);
        } catch (RuntimeException e) {
            log.warn("写操作审计落库失败 actionId={} tool={}", actionId, tool, e);
        }
    }

    /** 清理超过 retentionDays 天的审计记录（M6-09 默认 90 天）。 */
    public int purgeOlderThanDays(int retentionDays) {
        LocalDateTime cutoff = LocalDateTime.now().minusDays(Math.max(1, retentionDays));
        int removed = auditMapper.deleteOlderThan(cutoff);
        if (writeAuditMapper != null) {
            removed += writeAuditMapper.deleteOlderThan(cutoff);
        }
        return removed;
    }

    public static String maskSensitive(String text) {
        if (text == null) {
            return null;
        }
        String masked = text.replaceAll("1[3-9]\\d{9}", "1**********");
        return masked.length() > 250 ? masked.substring(0, 250) : masked;
    }

    private void publish(AgentToolAudit audit, boolean writeOp, boolean approved, String summary) {
        if (producer == null) {
            return;
        }
        try {
            AgentAuditEvent payload = new AgentAuditEvent(
                    audit.getTraceId(), audit.getUserId(), audit.getSessionId(), audit.getTool(),
                    audit.getHttpMethod(), audit.getPath(), audit.getArgsSummary(),
                    audit.getResultCode(), audit.getHttpStatus(), audit.getLatencyMs(), audit.getActionId(),
                    audit.getConfirmedAt(), writeOp, approved, summary);
            EventEnvelope<AgentAuditEvent> event = EventEnvelope.of(
                    EventType.AGENT_AUDIT, "hmdp-internal-api", audit.getUserId(), payload,
                    audit.getTraceId() == null ? TraceContext.currentTraceId() : audit.getTraceId());
            String tag = writeOp ? MqConstants.Tags.CHAT : MqConstants.Tags.TOOL_CALL;
            producer.sendAsync(MqConstants.Topics.AGENT_AUDIT, tag,
                    audit.getTraceId() + ":" + audit.getTool(), event)
                    .exceptionally(error -> {
                        log.warn("AGENT_AUDIT 事件发送失败 traceId={} tool={}",
                                audit.getTraceId(), audit.getTool(), error);
                        return null;
                    });
        } catch (RuntimeException e) {
            log.warn("AGENT_AUDIT 事件提交失败 traceId={} tool={}", audit.getTraceId(), audit.getTool(), e);
        }
    }
}
