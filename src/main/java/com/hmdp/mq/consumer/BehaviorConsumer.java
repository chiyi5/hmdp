package com.hmdp.mq.consumer;

import com.hmdp.mq.constant.MqConstants;
import com.hmdp.mq.event.EventEnvelope;
import com.hmdp.mq.event.payload.UserBehaviorEvent;
import com.hmdp.profile.UserPreferenceService;
import com.hmdp.seckill.AfterCommit;
import com.hmdp.utils.RedisConstants;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.util.concurrent.TimeUnit;

/**
 * 用户行为消费者（M6-02 / G1-B）：
 * 1. 同事务幂等消费（tb_message_consume_log）更新 tb_user_preference 并失效缓存；
 * 2. 事务提交后按行为增量更新商铺热度 ZSet（设计文档 3.5）。
 */
@Slf4j
@Component
@RocketMQMessageListener(
        topic = MqConstants.Topics.USER_BEHAVIOR,
        consumerGroup = MqConstants.Groups.PROFILE,
        selectorExpression = "*",
        consumeThreadNumber = 4,
        maxReconsumeTimes = MqConstants.MAX_RECONSUME_TIMES)
public class BehaviorConsumer extends AbstractEventConsumer<UserBehaviorEvent> {

    @Resource
    private UserPreferenceService preferenceService;

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    public BehaviorConsumer() {
        super(UserBehaviorEvent.class, MqConstants.Groups.PROFILE);
    }

    @Override
    protected void handle(EventEnvelope<UserBehaviorEvent> event, ConsumeContext context) {
        UserBehaviorEvent payload = event.getPayload();
        Long userId = event.getUserId();
        if (payload == null || userId == null || userId <= 0) {
            log.debug("忽略无效行为事件 eventId={}", event.getEventId());
            return;
        }
        preferenceService.applyBehavior(userId, payload);
        if (payload.getShopId() != null && payload.getTypeId() != null) {
            final Long shopId = payload.getShopId();
            final Long typeId = payload.getTypeId();
            final double heatDelta = heatDelta(payload.getBehavior());
            AfterCommit.run(() -> incrementShopHeat(typeId, shopId, heatDelta));
        }
    }

    private void incrementShopHeat(Long typeId, Long shopId, double delta) {
        if (delta <= 0 || stringRedisTemplate == null) {
            return;
        }
        try {
            String key = RedisConstants.SHOP_HEAT_KEY + typeId;
            stringRedisTemplate.opsForZSet().incrementScore(key, String.valueOf(shopId), delta);
            stringRedisTemplate.expire(key, 7, TimeUnit.DAYS);
        } catch (RuntimeException e) {
            log.debug("更新商铺热度失败 shopId={} typeId={}", shopId, typeId, e);
        }
    }

    private double heatDelta(String behavior) {
        if (behavior == null) {
            return 0.0;
        }
        switch (behavior.toUpperCase()) {
            case UserBehaviorEvent.VIEW:
                return 1.0;
            case UserBehaviorEvent.LIKE:
                return 2.0;
            case UserBehaviorEvent.FAVORITE:
                return 3.0;
            case UserBehaviorEvent.CLAIM:
                return 5.0;
            case UserBehaviorEvent.ORDER:
                return 10.0;
            default:
                return 0.0;
        }
    }
}
