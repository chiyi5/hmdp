package com.hmdp.mq.config;

import com.hmdp.mq.constant.MqConstants;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.common.TopicConfig;
import org.apache.rocketmq.common.protocol.body.ClusterInfo;
import org.apache.rocketmq.common.protocol.route.BrokerData;
import org.apache.rocketmq.tools.admin.DefaultMQAdminExt;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import java.util.Arrays;
import java.util.List;

/**
 * 启动时预建业务 Topic。
 *
 * 背景：消费者在 Topic 不存在时会先订阅失败，等生产者首次发送后最多 30 秒才刷新路由，
 * 期间的秒杀消息会“看起来没人消费”。这里在消费者启动前把 Topic 建好。
 * Broker 不可用时只告警，不阻塞启动（RocketMQ 允许稍后补建）。
 */
@Slf4j
@Component
public class MqTopicInitializer {

    @Value("${rocketmq.name-server}")
    private String namesrvAddr;

    @Value("${hmdp.mq.auto-create-topics:true}")
    private boolean enabled;

    @PostConstruct
    public void init() {
        if (!enabled) {
            return;
        }
        DefaultMQAdminExt admin = new DefaultMQAdminExt("hmdp-topic-init-" + System.nanoTime());
        admin.setNamesrvAddr(namesrvAddr);
        try {
            admin.start();
            ClusterInfo cluster = admin.examineBrokerClusterInfo();
            List<String> topics = Arrays.asList(
                    MqConstants.Topics.SECKILL_ORDER,
                    MqConstants.Topics.ORDER_TIMEOUT,
                    MqConstants.Topics.USER_BEHAVIOR,
                    MqConstants.Topics.CONTENT_CHANGE,
                    MqConstants.Topics.AGENT_AUDIT);
            for (BrokerData broker : cluster.getBrokerAddrTable().values()) {
                String brokerAddr = broker.selectBrokerAddr();
                if (brokerAddr == null) {
                    continue;
                }
                for (String topic : topics) {
                    admin.createAndUpdateTopicConfig(brokerAddr, new TopicConfig(topic, 4, 4, 6));
                }
            }
            log.info("MQ 业务 Topic 预建完成：{}", topics);
        } catch (Exception e) {
            log.warn("MQ 业务 Topic 预建失败（不阻塞启动，等待生产者触发自动建 Topic）：{}", e.getMessage());
        } finally {
            try {
                admin.shutdown();
            } catch (Exception ignore) {
                // ignore
            }
        }
    }
}
