package com.hmdp.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 消息消费幂等日志：同一 eventId + consumerGroup 只处理一次。 */
@Data
@TableName("tb_message_consume_log")
public class MessageConsumeLog {

    private String eventId;
    private String consumerGroup;
    private LocalDateTime consumedAt;
}
