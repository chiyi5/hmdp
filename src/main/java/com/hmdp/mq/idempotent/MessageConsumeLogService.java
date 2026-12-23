package com.hmdp.mq.idempotent;

import com.hmdp.mapper.MessageConsumeLogMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;

/**
 * 消费幂等组件（M1-05）。
 *
 * tryInsert 与业务写必须在同一个事务里调用：
 * - 业务成功但日志回滚 → 消息会被重复消费；
 * - 日志成功但业务回滚 → 消息会丢；
 * 同事务才能保证“处理效果恰好一次”。
 */
@Service
public class MessageConsumeLogService {

    @Resource
    private MessageConsumeLogMapper mapper;

    /**
     * @return true 表示首次消费；false 表示该 eventId 已被当前消费组处理过
     */
    public boolean tryInsert(String eventId, String consumerGroup) {
        try {
            mapper.insert(eventId, consumerGroup);
            return true;
        } catch (DuplicateKeyException e) {
            return false;
        }
    }

    public boolean exists(String eventId, String consumerGroup) {
        return eventId != null && mapper.count(eventId, consumerGroup) > 0;
    }
}
