package com.hmdp.mq;

import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.common.consumer.ConsumeFromWhere;
import org.apache.rocketmq.common.message.Message;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M0-03 验收：Java 客户端能发送并消费一条消息。
 *
 * 需要本地 RocketMQ 已启动（scripts/start-infra.ps1），执行：
 *   mvn -q test -Dtest=RocketMqSmokeTest -Dmq.it=true
 * 默认不执行，避免没有 MQ 时构建失败。
 */
@EnabledIfSystemProperty(named = "mq.it", matches = "true")
class RocketMqSmokeTest {

    private static final String TOPIC = "HMDP_M0_SMOKE";

    @Test
    void sendAndConsumeOneMessage() throws Exception {
        String namesrv = System.getProperty("mq.namesrv", "127.0.0.1:9876");
        String suffix = String.valueOf(System.currentTimeMillis());
        String payload = "hello-hmdp-" + suffix;
        AtomicReference<String> received = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);

        DefaultMQPushConsumer consumer = new DefaultMQPushConsumer("hmdp-m0-smoke-consumer-" + suffix);
        consumer.setNamesrvAddr(namesrv);
        consumer.setConsumeFromWhere(ConsumeFromWhere.CONSUME_FROM_LAST_OFFSET);
        // Topic 由首条消息自动创建；缩短路由拉取间隔，避免等默认的 30 秒
        consumer.setPollNameServerInterval(5000);
        consumer.setHeartbeatBrokerInterval(5000);
        consumer.subscribe(TOPIC, "*");
        consumer.registerMessageListener((MessageListenerConcurrently) (msgs, context) -> {
            received.set(new String(msgs.get(0).getBody(), StandardCharsets.UTF_8));
            latch.countDown();
            return ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
        });

        DefaultMQProducer producer = new DefaultMQProducer("hmdp-m0-smoke-producer-" + suffix);
        producer.setNamesrvAddr(namesrv);

        try {
            consumer.start();
            producer.start();
            Message message = new Message(TOPIC, "smoke", payload.getBytes(StandardCharsets.UTF_8));
            message.setKeys("smoke-" + suffix);
            producer.send(message);

            assertTrue(latch.await(45, TimeUnit.SECONDS), "45 秒内未消费到消息，检查 RocketMQ 与 brokerIP1");
            assertEquals(payload, received.get());
        } finally {
            producer.shutdown();
            consumer.shutdown();
        }
    }
}
