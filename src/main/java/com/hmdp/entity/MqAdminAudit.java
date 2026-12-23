package com.hmdp.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** MQ 管理操作审计（死信查询/重放）。 */
@Data
@TableName("tb_mq_admin_audit")
public class MqAdminAudit {

    @TableId(type = IdType.AUTO)
    private Long id;
    private String action;
    private String consumerGroup;
    private String eventId;
    private String messageId;
    private String operator;
    private String traceId;
    private String result;
    private LocalDateTime createdAt;
}
