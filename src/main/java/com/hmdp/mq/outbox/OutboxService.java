package com.hmdp.mq.outbox;

import com.hmdp.entity.OutboxMessage;
import com.hmdp.mapper.OutboxMapper;
import com.hmdp.mq.event.EventEnvelope;
import com.hmdp.mq.support.MqJsonCodec;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.Resource;

/**
 * 本地消息表（M1-06）。
 *
 * 业务方在自己的事务里调用 append()：业务写与 outbox 记录同事务，
 * 要么都成功，要么都回滚；随后由 OutboxPublisher 异步补偿投递。
 *
 * 适用场景：必须可靠送达、但允许延迟的事件（内容变更、画像、审计）。
 * 秒杀订单需要低延迟与结果未知语义，走 MessageProducer 直发 + 状态机，不经过 outbox。
 */
@Slf4j
@Service
public class OutboxService {

    @Resource
    private OutboxMapper outboxMapper;

    @Resource
    private MqJsonCodec codec;

    /**
     * 在当前业务事务中追加一条待投递事件。
     * 同一 eventId 重复调用只会落一条（event_id 唯一）。
     */
    @Transactional
    public boolean append(EventEnvelope<?> event, String topic, String tag) {
        OutboxMessage message = new OutboxMessage();
        message.setEventId(event.getEventId());
        message.setTopic(topic);
        message.setTag(tag);
        message.setPayload(codec.toJson(event));
        int inserted = outboxMapper.insertIgnore(message);
        if (inserted == 0) {
            log.debug("outbox 事件已存在 eventId={}", event.getEventId());
        }
        return inserted > 0;
    }
}
