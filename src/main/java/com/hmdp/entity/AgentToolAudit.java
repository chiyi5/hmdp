package com.hmdp.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.experimental.Accessors;

import java.io.Serializable;
import java.time.LocalDateTime;

/** 内部工具调用审计（M3-07）。表是事实来源，MQ 事件用于后续异步观测。 */
@Data
@EqualsAndHashCode(callSuper = false)
@Accessors(chain = true)
@TableName("tb_agent_tool_audit")
public class AgentToolAudit implements Serializable {

    private static final long serialVersionUID = 1L;

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    private String traceId;

    private Long userId;

    private String sessionId;

    private String tool;

    private String httpMethod;

    private String path;

    private String argsSummary;

    private String resultCode;

    private Integer httpStatus;

    private Integer latencyMs;

    private String actionId;

    private LocalDateTime confirmedAt;

    private Integer isWrite;

    private LocalDateTime createdAt;
}
