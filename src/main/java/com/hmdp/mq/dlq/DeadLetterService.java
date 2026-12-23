package com.hmdp.mq.dlq;

import com.hmdp.mq.constant.MqConstants;
import com.hmdp.mq.event.EventEnvelope;
import com.hmdp.mq.event.Ulid;
import com.hmdp.mq.idempotent.MessageConsumeLogService;
import com.hmdp.mq.producer.MessageProducer;
import com.hmdp.mq.producer.SendOutcome;
import com.hmdp.mq.support.MqJsonCodec;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.client.consumer.DefaultMQPullConsumer;
import org.apache.rocketmq.client.consumer.PullResult;
import org.apache.rocketmq.client.consumer.PullStatus;
import org.apache.rocketmq.common.message.MessageConst;
import org.apache.rocketmq.common.message.MessageExt;
import org.apache.rocketmq.common.message.MessageQueue;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * 死信查询与重放（M1-07）。
 *
 * 实现方式：用临时 PullConsumer 扫描 %DLQ%{group} 的消息。
 * 重放不删除死信（RocketMQ 没有单条删除语义），靠两层幂等保证不会重复生效：
 *   1. 重放前检查 tb_message_consume_log(eventId, group) 是否已存在；
 *   2. 消费者自身的 eventId 幂等。
 */
@Slf4j
@Service
public class DeadLetterService {

    @Value("${rocketmq.name-server}")
    private String namesrvAddr;

    @Resource
    private MqJsonCodec codec;

    @Resource
    private MessageConsumeLogService consumeLogService;

    @Resource
    private MessageProducer producer;

    @Resource
    private MqAuditService auditService;

    public List<DeadLetterMessage> list(String group, int limit) {
        validateGroup(group);
        List<MessageExt> messages = scan(group, clamp(limit));
        List<DeadLetterMessage> result = new ArrayList<>(messages.size());
        for (MessageExt message : messages) {
            result.add(toView(message));
        }
        return result;
    }

    public DeadLetterReplayResult replay(String group, String messageId, String operator) {
        validateGroup(group);
        if (messageId == null || messageId.isEmpty()) {
            throw new IllegalArgumentException("messageId 不能为空");
        }
        List<MessageExt> messages = scan(group, 500);
        MessageExt target = null;
        for (MessageExt message : messages) {
            if (messageId.equals(message.getMsgId())) {
                target = message;
                break;
            }
        }
        if (target == null) {
            auditService.record("DLQ_REPLAY", group, null, messageId, operator, DeadLetterReplayResult.NOT_FOUND);
            return new DeadLetterReplayResult(messageId, null, DeadLetterReplayResult.NOT_FOUND, "死信中未找到该消息");
        }

        String originTopic = originTopic(target);
        if (originTopic == null || originTopic.isEmpty()) {
            auditService.record("DLQ_REPLAY", group, null, messageId, operator, DeadLetterReplayResult.INVALID);
            return new DeadLetterReplayResult(messageId, null, DeadLetterReplayResult.INVALID, "缺少原始 Topic 属性");
        }

        EventEnvelope<Object> event;
        try {
            event = codec.parseEnvelope(new String(target.getBody(), StandardCharsets.UTF_8), Object.class);
        } catch (Exception e) {
            auditService.record("DLQ_REPLAY", group, null, messageId, operator, DeadLetterReplayResult.INVALID);
            return new DeadLetterReplayResult(messageId, null, DeadLetterReplayResult.INVALID, "消息体不是合法信封");
        }

        if (consumeLogService.exists(event.getEventId(), group)) {
            auditService.record("DLQ_REPLAY", group, event.getEventId(), messageId, operator,
                    DeadLetterReplayResult.ALREADY_CONSUMED);
            return new DeadLetterReplayResult(messageId, event.getEventId(),
                    DeadLetterReplayResult.ALREADY_CONSUMED, "该事件已被本消费组处理，拒绝重复重放");
        }

        SendOutcome outcome = producer.send(originTopic, target.getTags(), target.getKeys(), event);
        String result = outcome.isOk() ? DeadLetterReplayResult.SENT : DeadLetterReplayResult.SEND_FAILED;
        auditService.record("DLQ_REPLAY", group, event.getEventId(), messageId, operator, result);
        return new DeadLetterReplayResult(messageId, event.getEventId(), result, outcome.toString());
    }

    private DeadLetterMessage toView(MessageExt message) {
        String body = new String(message.getBody(), StandardCharsets.UTF_8);
        String eventId = null;
        String eventType = null;
        try {
            EventEnvelope<Object> event = codec.parseEnvelope(body, Object.class);
            eventId = event.getEventId();
            eventType = event.getEventType();
        } catch (Exception ignore) {
            // 非信封消息也允许查看，eventId/eventType 留空
        }
        return new DeadLetterMessage(
                message.getMsgId(),
                originTopic(message),
                message.getTags(),
                message.getKeys(),
                eventId,
                eventType,
                body,
                message.getStoreTimestamp(),
                message.getReconsumeTimes());
    }

    /**
     * DLQ 消息的原始主题：Broker 写 REAL_TOPIC，客户端回退写 RETRY_TOPIC，两者都兼容。
     */
    private String originTopic(MessageExt message) {
        String topic = message.getProperty(MessageConst.PROPERTY_REAL_TOPIC);
        if (topic == null || topic.isEmpty()) {
            topic = message.getProperty(MessageConst.PROPERTY_RETRY_TOPIC);
        }
        return topic;
    }

    private List<MessageExt> scan(String group, int limit) {
        String dlqTopic = MqConstants.Topics.dlq(group);
        DefaultMQPullConsumer consumer = new DefaultMQPullConsumer("hmdp-dlq-inspector-" + Ulid.next());
        consumer.setNamesrvAddr(namesrvAddr);
        List<MessageExt> result = new ArrayList<>();
        try {
            consumer.start();
            Set<MessageQueue> queues;
            try {
                queues = consumer.fetchSubscribeMessageQueues(dlqTopic);
            } catch (Exception e) {
                if (e.getMessage() != null && e.getMessage().contains("not exist")) {
                    return Collections.emptyList();
                }
                throw e;
            }
            for (MessageQueue queue : queues) {
                long minOffset = consumer.minOffset(queue);
                long maxOffset = consumer.maxOffset(queue);
                // 只看最近 limit 条，避免死信长期累积后新消息被旧消息挤出视野
                long offset = Math.max(minOffset, maxOffset - limit);
                long max = maxOffset;
                while (offset < max && result.size() < limit) {
                    int batch = Math.min(32, limit - result.size());
                    PullResult pull = consumer.pull(queue, "*", offset, batch);
                    if (pull.getPullStatus() == PullStatus.FOUND && pull.getMsgFoundList() != null) {
                        result.addAll(pull.getMsgFoundList());
                    }
                    long next = pull.getNextBeginOffset();
                    if (next <= offset) {
                        break;
                    }
                    offset = next;
                    if (pull.getPullStatus() != PullStatus.FOUND) {
                        break;
                    }
                }
            }
            return result;
        } catch (Exception e) {
            throw new IllegalStateException("读取死信失败：" + e.getMessage(), e);
        } finally {
            try {
                consumer.shutdown();
            } catch (Exception ignore) {
                // ignore
            }
        }
    }

    private int clamp(int limit) {
        return Math.min(Math.max(limit, 1), 200);
    }

    private void validateGroup(String group) {
        // 生产消费组白名单；M1 集成测试使用 hmdp-it-* 隔离组，避免污染真实死信队列
        if (MqConstants.Groups.ALL.contains(group)) {
            return;
        }
        if (group != null && group.startsWith("hmdp-it-")) {
            return;
        }
        throw new IllegalArgumentException("未知消费组：" + group);
    }
}
