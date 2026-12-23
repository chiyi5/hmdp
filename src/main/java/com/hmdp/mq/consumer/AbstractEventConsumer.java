package com.hmdp.mq.consumer;

import com.hmdp.mq.constant.MqConstants;
import com.hmdp.mq.event.EventEnvelope;
import com.hmdp.mq.idempotent.MessageConsumeLogService;
import com.hmdp.mq.metrics.MqMetrics;
import com.hmdp.mq.support.MqJsonCodec;
import com.hmdp.mq.support.TraceContext;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.common.message.MessageExt;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.springframework.transaction.support.TransactionTemplate;

import javax.annotation.Resource;
import java.nio.charset.StandardCharsets;

/**
 * 消费基座（M1-04）。
 *
 * 固定流程：
 *   解析信封 → 校验版本 → 幂等插入 + 业务处理（同一事务） → 记录指标 → 返回成功
 * 任一步抛异常都会让容器返回 RECONSUME_LATER：
 *   - 事务回滚，幂等日志一并回滚；
 *   - 超过 maxReconsumeTimes 后由 RocketMQ 投递到 %DLQ%{consumerGroup}。
 *
 * 子类只需要：
 *   1. 继承本类并传入 payload 类型与消费组；
 *   2. 加 @RocketMQMessageListener 注解；
 *   3. 实现 handle。
 */
@Slf4j
public abstract class AbstractEventConsumer<T> implements RocketMQListener<MessageExt> {

    private final Class<T> payloadType;
    private final String consumerGroup;

    @Resource
    private MqJsonCodec codec;

    @Resource
    private MessageConsumeLogService consumeLogService;

    @Resource
    private TransactionTemplate transactionTemplate;

    @Resource
    private MqMetrics metrics;

    protected AbstractEventConsumer(Class<T> payloadType, String consumerGroup) {
        this.payloadType = payloadType;
        this.consumerGroup = consumerGroup;
    }

    @Override
    public final void onMessage(MessageExt message) {
        long start = System.currentTimeMillis();
        String body = new String(message.getBody(), StandardCharsets.UTF_8);
        String traceId = message.getUserProperty(MqConstants.Headers.TRACE_ID);
        TraceContext.setTraceId(traceId);

        ConsumeContext context = new ConsumeContext(
                consumerGroup,
                message.getMsgId(),
                message.getTopic(),
                message.getTags(),
                message.getReconsumeTimes(),
                traceId,
                message.getStoreTimestamp());

        String eventId = null;
        EventEnvelope<T> event = null;
        try {
            event = codec.parseEnvelope(body, payloadType);
            eventId = event.getEventId();
            validate(event);

            final String finalEventId = eventId;
            final EventEnvelope<T> finalEvent = event;
            Boolean firstConsume = transactionTemplate.execute(status -> {
                if (!consumeLogService.tryInsert(finalEventId, consumerGroup)) {
                    return Boolean.FALSE;
                }
                try {
                    handle(finalEvent, context);
                } catch (RuntimeException e) {
                    throw e;
                } catch (Exception e) {
                    throw new IllegalStateException("业务处理失败：" + consumerGroup, e);
                }
                return Boolean.TRUE;
            });

            long latency = System.currentTimeMillis() - start;
            if (Boolean.FALSE.equals(firstConsume)) {
                metrics.recordConsume(consumerGroup, "DUPLICATE", latency);
                log.info("重复消息已跳过 group={} eventId={} msgId={} traceId={}",
                        consumerGroup, eventId, context.getMessageId(), traceId);
            } else {
                metrics.recordConsume(consumerGroup, "SUCCESS", latency);
                log.debug("消息消费成功 group={} eventId={} msgId={} cost={}ms",
                        consumerGroup, eventId, context.getMessageId(), latency);
            }
        } catch (Exception e) {
            long latency = System.currentTimeMillis() - start;
            metrics.recordConsume(consumerGroup, "FAILED", latency);
            log.error("消息消费失败 group={} eventId={} msgId={} reconsumeTimes={} traceId={}",
                    consumerGroup, eventId, context.getMessageId(), context.getReconsumeTimes(), traceId, e);
            // 到达最大重试次数时给业务一次“最终失败”的处理机会（如置请求 FAILED + 回补库存）
            if (context.getReconsumeTimes() + 1 >= maxAttempts()) {
                try {
                    onExhausted(event, context, e);
                } catch (Exception hookError) {
                    log.error("onExhausted 处理失败 group={} eventId={}", consumerGroup, eventId, hookError);
                }
            }
            // 抛出后由 RocketMQ 容器返回 RECONSUME_LATER，超限进入死信
            throw new IllegalStateException("consume failed: " + consumerGroup, e);
        } finally {
            TraceContext.clear();
        }
    }

    /** 业务处理；在事务内执行，抛出异常即整体回滚并重投。 */
    protected abstract void handle(EventEnvelope<T> event, ConsumeContext context) throws Exception;

    /** 最大投递次数，默认与 RocketMQ maxReconsumeTimes 一致。 */
    protected int maxAttempts() {
        return MqConstants.MAX_RECONSUME_TIMES;
    }

    /**
     * 重试耗尽、即将进入死信前的回调。
     * 在业务事务已经回滚之后执行，适合做“置失败 + 回补库存”这类收尾。
     */
    protected void onExhausted(EventEnvelope<T> event, ConsumeContext context, Exception error) {
        // 默认不做处理
    }

    /** 当前消费者支持的最大信封版本，默认 1。 */
    protected int maxSupportedVersion() {
        return EventEnvelope.CURRENT_VERSION;
    }

    protected String consumerGroup() {
        return consumerGroup;
    }

    private void validate(EventEnvelope<T> event) {
        if (event.getEventId() == null || event.getEventId().isEmpty()) {
            throw new IllegalArgumentException("eventId 为空");
        }
        if (event.getEventType() == null || event.getEventType().isEmpty()) {
            throw new IllegalArgumentException("eventType 为空");
        }
        if (event.getVersion() < 1 || event.getVersion() > maxSupportedVersion()) {
            throw new IllegalArgumentException("不支持的消息版本：" + event.getVersion());
        }
    }
}
