package com.hmdp.mq.producer;

import com.hmdp.mq.constant.MqConstants;
import com.hmdp.mq.event.EventEnvelope;
import com.hmdp.mq.metrics.MqMetrics;
import com.hmdp.mq.support.MqJsonCodec;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.client.exception.MQBrokerException;
import org.apache.rocketmq.client.producer.SendCallback;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.springframework.messaging.Message;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.util.concurrent.CompletableFuture;

/**
 * 统一消息生产者（M1-03）。
 *
 * 职责：
 * - 统一 Destination(topic:tag)、messageKey、traceId 与信封序列化；
 * - 把 RocketMQ 的发送结果收敛成 SEND_OK / SEND_FAILED / SEND_UNKNOWN；
 * - 记录耗时与失败日志，指标由 MqMetrics 输出。
 */
@Slf4j
@Component
public class MessageProducer implements EventSender {

    private static final long DEFAULT_TIMEOUT_MS = 3000L;

    @Resource
    private RocketMQTemplate rocketMQTemplate;

    @Resource
    private MqJsonCodec codec;

    @Resource
    private MqMetrics metrics;

    public SendOutcome send(String topic, String tag, String key, EventEnvelope<?> event) {
        return doSend(topic, tag, key, event, DEFAULT_TIMEOUT_MS, -1);
    }

    /** 秒杀接单需要 500ms 级超时，把“失败”和“未知”分开处理。 */
    public SendOutcome send(String topic, String tag, String key, EventEnvelope<?> event, long timeoutMs) {
        return doSend(topic, tag, key, event, timeoutMs, -1);
    }

    public SendOutcome sendDelay(String topic, String tag, String key, EventEnvelope<?> event, int delayLevel) {
        return doSend(topic, tag, key, event, DEFAULT_TIMEOUT_MS, delayLevel);
    }

    public CompletableFuture<SendOutcome> sendAsync(String topic, String tag, String key, EventEnvelope<?> event) {
        CompletableFuture<SendOutcome> future = new CompletableFuture<>();
        long start = System.currentTimeMillis();
        try {
            Message<String> message = buildMessage(key, event);
            rocketMQTemplate.asyncSend(destination(topic, tag), message, new SendCallback() {
                @Override
                public void onSuccess(SendResult result) {
                    long latency = System.currentTimeMillis() - start;
                    SendOutcome outcome = toOutcome(result, latency);
                    metrics.recordSend(outcome.getStatus().name(), latency);
                    future.complete(outcome);
                }

                @Override
                public void onException(Throwable e) {
                    long latency = System.currentTimeMillis() - start;
                    SendOutcome outcome = classify(e, latency);
                    log.warn("MQ 异步发送失败 topic={} tag={} key={} traceId={} outcome={}",
                            topic, tag, key, event.getTraceId(), outcome);
                    metrics.recordSend(outcome.getStatus().name(), latency);
                    future.complete(outcome);
                }
            });
        } catch (Exception e) {
            long latency = System.currentTimeMillis() - start;
            SendOutcome outcome = classify(e, latency);
            log.warn("MQ 异步发送提交失败 topic={} tag={} key={} traceId={} outcome={}",
                    topic, tag, key, event.getTraceId(), outcome);
            metrics.recordSend(outcome.getStatus().name(), latency);
            future.complete(outcome);
        }
        return future;
    }

    private SendOutcome doSend(String topic, String tag, String key, EventEnvelope<?> event,
                               long timeoutMs, int delayLevel) {
        long start = System.currentTimeMillis();
        try {
            Message<String> message = buildMessage(key, event);
            SendResult result;
            if (delayLevel > 0) {
                result = rocketMQTemplate.syncSend(destination(topic, tag), message, timeoutMs, delayLevel);
            } else {
                result = rocketMQTemplate.syncSend(destination(topic, tag), message, timeoutMs);
            }
            long latency = System.currentTimeMillis() - start;
            SendOutcome outcome = toOutcome(result, latency);
            metrics.recordSend(outcome.getStatus().name(), latency);
            if (!outcome.isOk()) {
                log.warn("MQ 发送结果非 OK topic={} tag={} key={} traceId={} outcome={}",
                        topic, tag, key, event.getTraceId(), outcome);
            }
            return outcome;
        } catch (Exception e) {
            long latency = System.currentTimeMillis() - start;
            SendOutcome outcome = classify(e, latency);
            log.warn("MQ 发送异常 topic={} tag={} key={} traceId={} outcome={}",
                    topic, tag, key, event.getTraceId(), outcome);
            metrics.recordSend(outcome.getStatus().name(), latency);
            return outcome;
        }
    }

    private Message<String> buildMessage(String key, EventEnvelope<?> event) {
        String body = codec.toJson(event);
        MessageBuilder<String> builder = MessageBuilder.withPayload(body)
                .setHeader(org.apache.rocketmq.spring.support.RocketMQHeaders.KEYS, key)
                .setHeader(MqConstants.Headers.TRACE_ID, event.getTraceId())
                .setHeader(MqConstants.Headers.EVENT_ID, event.getEventId())
                .setHeader(MqConstants.Headers.EVENT_TYPE, event.getEventType());
        return builder.build();
    }

    private String destination(String topic, String tag) {
        return tag == null || tag.isEmpty() ? topic : topic + ":" + tag;
    }

    private SendOutcome toOutcome(SendResult result, long latency) {
        if (result == null) {
            return SendOutcome.unknown(latency, "SendResult 为空");
        }
        // 只有 SEND_OK 认为确定成功；刷盘/从节点超时等都可能已被 Broker 接收
        if (result.getSendStatus() == SendStatus.SEND_OK) {
            return SendOutcome.ok(result.getMsgId(), latency);
        }
        return SendOutcome.unknown(latency, "SendStatus=" + result.getSendStatus());
    }

    /**
     * 异常分类（M1-03 / M7-05 F3 故障演练校准）：
     * - 确定未入队（Broker 拒绝、消息过大、连接未建立 RemotingConnectException / ConnectException、无路由）→ FAILED（可安全立即回补）；
     * - 已发未回（读超时 RemotingTimeoutException、未知网络抖动）→ UNKNOWN（绝不盲目回补，交由核查任务兜底）。
     */
    private SendOutcome classify(Throwable error, long latency) {
        Throwable cause = error;
        while (cause != null) {
            if (cause instanceof MQBrokerException) {
                return SendOutcome.failed(latency, cause.getClass().getSimpleName() + ":" + cause.getMessage());
            }
            if (cause instanceof java.net.ConnectException) {
                return SendOutcome.failed(latency, "ConnectException:" + cause.getMessage());
            }
            String simpleName = cause.getClass().getSimpleName();
            if (simpleName.contains("MessageTooLarge") || simpleName.contains("RemotingConnectException")) {
                return SendOutcome.failed(latency, simpleName + ":" + cause.getMessage());
            }
            String msg = cause.getMessage();
            if (msg != null && (msg.contains("No route info of this topic")
                    || msg.contains("connect to") && msg.contains("failed"))) {
                return SendOutcome.failed(latency, simpleName + ":" + msg);
            }
            cause = cause.getCause();
        }
        return SendOutcome.unknown(latency, error == null ? "unknown" : error.toString());
    }
}
