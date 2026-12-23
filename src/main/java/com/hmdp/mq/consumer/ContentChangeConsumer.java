package com.hmdp.mq.consumer;

import com.hmdp.agent.AgentMetrics;
import com.hmdp.internal.rag.RagSyncClient;
import com.hmdp.mq.constant.MqConstants;
import com.hmdp.mq.event.EventEnvelope;
import com.hmdp.mq.event.payload.ContentChangedEvent;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;

/**
 * 内容变更消费者（M5-11）。
 *
 * Java 消费 MQ，Python 只暴露幂等的 /internal/rag/sync：
 * Python 侧 RocketMQ 生态不成熟，消费位点/重试/死信交给 Java 更可控。
 * 调用失败直接抛异常，由基座按 RECONSUME_LATER 重试并最终进死信。
 */
@Slf4j
@Component
@RocketMQMessageListener(
        topic = MqConstants.Topics.CONTENT_CHANGE,
        consumerGroup = MqConstants.Groups.INDEX,
        selectorExpression = "*",
        consumeThreadNumber = 4,
        maxReconsumeTimes = MqConstants.MAX_RECONSUME_TIMES)
public class ContentChangeConsumer extends AbstractEventConsumer<ContentChangedEvent> {

    @Resource
    private RagSyncClient ragSyncClient;

    @Autowired(required = false)
    private AgentMetrics agentMetrics;

    public ContentChangeConsumer() {
        super(ContentChangedEvent.class, MqConstants.Groups.INDEX);
    }

    @Override
    protected void handle(EventEnvelope<ContentChangedEvent> event, ConsumeContext context) {
        ContentChangedEvent payload = event.getPayload();
        if (payload == null || payload.getDocType() == null || payload.getSourceId() == null) {
            throw new IllegalArgumentException("内容变更事件缺少 docType/sourceId");
        }
        try {
            ragSyncClient.sync(payload.getDocType(), payload.getSourceId(), payload.getOp());
            if (agentMetrics != null) {
                agentMetrics.recordRagSync(payload.getOp(), "ok");
            }
            log.info("RAG 增量同步完成 docType={} sourceId={} op={} eventId={}",
                    payload.getDocType(), payload.getSourceId(), payload.getOp(), event.getEventId());
        } catch (RuntimeException e) {
            if (agentMetrics != null) {
                agentMetrics.recordRagSync(payload.getOp(), "failed");
            }
            throw e;
        }
    }
}
