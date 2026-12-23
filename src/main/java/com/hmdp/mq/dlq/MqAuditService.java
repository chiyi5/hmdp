package com.hmdp.mq.dlq;

import com.hmdp.entity.MqAdminAudit;
import com.hmdp.mapper.MqAdminAuditMapper;
import com.hmdp.mq.support.TraceContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.util.List;

/** 死信管理操作审计：每次查询/重放都留痕，可按 traceId 还原。 */
@Slf4j
@Service
public class MqAuditService {

    @Resource
    private MqAdminAuditMapper mapper;

    public void record(String action, String consumerGroup, String eventId, String messageId,
                       String operator, String result) {
        MqAdminAudit audit = new MqAdminAudit();
        audit.setAction(action);
        audit.setConsumerGroup(consumerGroup);
        audit.setEventId(eventId);
        audit.setMessageId(messageId);
        audit.setOperator(operator == null ? "admin" : operator);
        audit.setTraceId(TraceContext.currentTraceId());
        audit.setResult(result);
        try {
            mapper.insert(audit);
        } catch (Exception e) {
            // 审计失败不能阻断重放，但要留下错误日志
            log.error("写入 MQ 管理审计失败 action={} group={} messageId={}", action, consumerGroup, messageId, e);
        }
        log.info("MQ 管理操作 action={} group={} eventId={} messageId={} operator={} result={} traceId={}",
                action, consumerGroup, eventId, messageId, operator, result, TraceContext.currentTraceId());
    }

    public List<MqAdminAudit> recent(String group, int limit) {
        return mapper.findRecent(group, Math.min(Math.max(limit, 1), 100));
    }
}
