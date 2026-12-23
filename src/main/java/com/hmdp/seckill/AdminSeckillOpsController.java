package com.hmdp.seckill;

import com.hmdp.dto.Result;
import com.hmdp.entity.SeckillRequest;
import com.hmdp.mq.constant.MqConstants;
import com.hmdp.mq.event.EventEnvelope;
import com.hmdp.mq.event.EventType;
import com.hmdp.mq.event.payload.SeckillOrderRequestedEvent;
import com.hmdp.mq.producer.MessageProducer;
import com.hmdp.mq.producer.SendOutcome;
import com.hmdp.mq.support.TraceContext;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.spring.support.DefaultRocketMQListenerContainer;
import org.springframework.context.ApplicationContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.Resource;
import java.util.HashMap;
import java.util.Map;

/**
 * 秒杀故障注入与运维接口（仅 ADMIN_TOKEN 可访问）。
 *
 * 用途：G2/M7 取证时无需重启服务即可：
 * - suspend/resume 指定消费组（模拟消费者停止拉取）；
 * - 重投同一 requestId 的事件（验证消费幂等）；
 * - 手动触发对账（验证差异识别与安全修复）。
 */
@RestController
@RequestMapping("/admin/seckill")
public class AdminSeckillOpsController {

    @Resource
    private ApplicationContext applicationContext;

    @Resource
    private SeckillReconcileService reconcileService;

    @Resource
    private SeckillRequestService requestService;

    @Resource
    private MessageProducer producer;

    @PostMapping("/consumers/{action}")
    public Result consumer(@PathVariable("action") String action, @RequestParam("group") String group) {
        for (DefaultRocketMQListenerContainer container
                : applicationContext.getBeansOfType(DefaultRocketMQListenerContainer.class).values()) {
            if (!group.equals(container.getConsumerGroup())) {
                continue;
            }
            DefaultMQPushConsumer consumer = container.getConsumer();
            if (consumer == null) {
                return Result.fail("消费者未启动：" + group);
            }
            if ("suspend".equals(action)) {
                consumer.suspend();
            } else if ("resume".equals(action)) {
                consumer.resume();
            } else {
                return Result.fail("action 只支持 suspend / resume");
            }
            Map<String, Object> data = new HashMap<>();
            data.put("group", group);
            data.put("action", action);
            return Result.ok(data);
        }
        return Result.fail("未找到消费组：" + group);
    }

    @GetMapping("/consumers")
    public Result consumerState(@RequestParam(value = "group", required = false) String group) {
        Map<String, Object> data = new HashMap<>();
        for (DefaultRocketMQListenerContainer container
                : applicationContext.getBeansOfType(DefaultRocketMQListenerContainer.class).values()) {
            if (group == null || group.equals(container.getConsumerGroup())) {
                data.put(container.getConsumerGroup(), container.getConsumer() != null);
            }
        }
        if (data.isEmpty()) {
            return Result.fail("未找到消费组：" + (group == null ? "all" : group));
        }
        return Result.ok(data);
    }

    @PostMapping("/reconcile/run")
    public Result reconcile() {
        reconcileService.reconcile();
        return Result.ok("reconcile triggered");
    }

    /**
     * 用同一 requestId 重投事件；eventId 复用 requestId，消费日志应拦截第二次处理。
     */
    @PostMapping("/redeliver")
    public Result redeliver(@RequestParam("requestId") String requestId) {
        SeckillRequest request = requestService.get(requestId);
        if (request == null) {
            return Result.fail("请求不存在：" + requestId);
        }
        SeckillOrderRequestedEvent payload = new SeckillOrderRequestedEvent(
                request.getRequestId(), request.getUserId(), request.getVoucherId(), "admin-redeliver");
        EventEnvelope<SeckillOrderRequestedEvent> event = EventEnvelope.of(
                EventType.SECKILL_ORDER_REQUESTED, "hmdp-admin", request.getUserId(),
                payload, TraceContext.currentTraceId());
        event.setEventId(requestId);
        SendOutcome outcome = producer.send(MqConstants.Topics.SECKILL_ORDER, MqConstants.Tags.CREATE,
                request.getUserId() + ":" + request.getVoucherId(), event, 3000L);
        Map<String, Object> data = new HashMap<>();
        data.put("requestId", requestId);
        data.put("outcome", outcome.getStatus().name());
        data.put("messageId", outcome.getMessageId());
        return Result.ok(data);
    }
}
