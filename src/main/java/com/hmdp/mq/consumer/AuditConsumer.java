package com.hmdp.mq.consumer;

import com.hmdp.internal.audit.AgentAuditService;
import com.hmdp.mq.constant.MqConstants;
import com.hmdp.mq.event.EventEnvelope;
import com.hmdp.mq.event.payload.AgentAuditEvent;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;

/**
 * Agent 审计事件消费者（M6-09 / G1-B 收尾）。
 *
 * 消费 AGENT_AUDIT 主题：
 * 1. 同事务幂等消费（tb_message_consume_log）；
 * 2. 对写操作幂等归档/补全 tb_agent_write_audit；
 * 3. 输出 Micrometer 指标 hmdp.agent.audit.consumed，补齐 G1-B 五类业务事件闭环。
 */
@Slf4j
@Component
@RocketMQMessageListener(
        topic = MqConstants.Topics.AGENT_AUDIT,
        consumerGroup = MqConstants.Groups.AUDIT,
        selectorExpression = "*",
        consumeThreadNumber = 2,
        maxReconsumeTimes = MqConstants.MAX_RECONSUME_TIMES)
public class AuditConsumer extends AbstractEventConsumer<AgentAuditEvent> {

    @Resource
    private AgentAuditService auditService;

    private MeterRegistry meterRegistry;

    public AuditConsumer() {
        super(AgentAuditEvent.class, MqConstants.Groups.AUDIT);
    }

    @Autowired(required = false)
    public void setMeterRegistry(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    @Override
    protected void handle(EventEnvelope<AgentAuditEvent> event, ConsumeContext context) {
        AgentAuditEvent payload = event.getPayload();
        if (payload == null) {
            return;
        }
        boolean writeOp = Boolean.TRUE.equals(payload.getWriteOp())
                || AgentAuditService.isWriteTool(payload.getTool());
        if (writeOp && payload.getActionId() != null && !payload.getActionId().isEmpty()) {
            auditService.upsertWriteAudit(
                    payload.getTraceId(),
                    payload.getUserId(),
                    payload.getSessionId(),
                    payload.getActionId(),
                    payload.getTool(),
                    payload.getSummary() != null ? payload.getSummary() : payload.getArgsSummary(),
                    payload.getApproved() == null || Boolean.TRUE.equals(payload.getApproved()),
                    payload.getConfirmedAt(),
                    payload.getResultCode(),
                    payload.getHttpStatus(),
                    payload.getLatencyMs());
        }
        if (meterRegistry != null) {
            meterRegistry.counter("hmdp.agent.audit.consumed",
                    "tool", payload.getTool() == null ? "unknown" : payload.getTool(),
                    "write", String.valueOf(writeOp)).increment();
        }
        log.debug("消费 AGENT_AUDIT 完成 eventId={} traceId={} tool={} write={}",
                event.getEventId(), payload.getTraceId(), payload.getTool(), writeOp);
    }
}
