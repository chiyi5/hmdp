package com.hmdp.mq.metrics;

import com.hmdp.mq.constant.MqConstants;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.common.admin.ConsumeStats;
import org.apache.rocketmq.common.admin.TopicOffset;
import org.apache.rocketmq.common.admin.TopicStatsTable;
import org.apache.rocketmq.tools.admin.DefaultMQAdminExt;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import javax.annotation.PreDestroy;
import javax.annotation.Resource;

/**
 * 堆积量与死信数采集（M1-08）。
 *
 * DefaultMQAdminExt 是重量级客户端（线程池 + Netty），这里复用单例并在销毁时关闭，
 * 避免每 60 秒 new/shutdown 带来的连接与线程抖动。
 *
 * 采集成功写 hmdp.mq.backlog / hmdp.mq.dlq.messages，并写 hmdp.mq.metrics.available=1；
 * 采集失败写 available=0。健康脚本必须先判断 available，避免把“没有指标”当成“值为 0”。
 */
@Slf4j
@Component
public class MqBacklogTask {

    @Value("${rocketmq.name-server}")
    private String namesrvAddr;

    @Resource
    private MqMetrics metrics;

    private volatile DefaultMQAdminExt adminExt;

    @Scheduled(fixedDelayString = "${hmdp.mq.metrics.interval-ms:60000}",
            initialDelayString = "${hmdp.mq.metrics.initial-delay-ms:30000}")
    public void collect() {
        for (String group : MqConstants.Groups.ALL) {
            try {
                collectGroup(group);
            } catch (Exception e) {
                metrics.updateAvailability(group, false);
                log.debug("采集 MQ 指标失败 group={} err={}", group, e.getMessage());
            }
        }
    }

    private void collectGroup(String group) throws Exception {
        DefaultMQAdminExt admin = admin();
        boolean available = false;

        try {
            ConsumeStats stats = admin.examineConsumeStats(group);
            if (stats != null) {
                metrics.updateBacklog(group, stats.computeTotalDiff());
                available = true;
            }
        } catch (Exception e) {
            // 消费组尚未上线（M2/M5/M6 之前）会返回 CODE 17，属于预期噪音
            log.debug("查询消费堆积失败 group={} err={}", group, e.getMessage());
        }

        try {
            TopicStatsTable topicStats = admin.examineTopicStats(MqConstants.Topics.dlq(group));
            long total = 0L;
            if (topicStats != null && topicStats.getOffsetTable() != null) {
                for (TopicOffset offset : topicStats.getOffsetTable().values()) {
                    total += offset == null ? 0L : offset.getMaxOffset();
                }
            }
            metrics.updateDlqCount(group, total);
            available = true;
        } catch (Exception e) {
            log.debug("查询死信数量失败 group={} err={}", group, e.getMessage());
        }

        metrics.updateAvailability(group, available);
    }

    private DefaultMQAdminExt admin() throws Exception {
        DefaultMQAdminExt current = adminExt;
        if (current != null) {
            return current;
        }
        synchronized (this) {
            if (adminExt == null) {
                DefaultMQAdminExt created = new DefaultMQAdminExt("hmdp-mq-admin");
                created.setNamesrvAddr(namesrvAddr);
                created.start();
                adminExt = created;
                log.info("MQ 指标采集客户端已启动 namesrv={}", namesrvAddr);
            }
            return adminExt;
        }
    }

    @PreDestroy
    public void close() {
        DefaultMQAdminExt current = adminExt;
        if (current != null) {
            try {
                current.shutdown();
            } catch (Exception ignore) {
                // ignore
            }
            adminExt = null;
        }
    }
}
