package com.hmdp.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.experimental.Accessors;

import java.io.Serializable;
import java.time.LocalDateTime;

/** Agent 写操作与用户确认独立审计表（M6-09），保留 90 天。 */
@Data
@EqualsAndHashCode(callSuper = false)
@Accessors(chain = true)
@TableName("tb_agent_write_audit")
public class AgentWriteAudit implements Serializable {

    private static final long serialVersionUID = 1L;

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    private String traceId;

    private Long userId;

    private String sessionId;

    private String actionId;

    private String tool;

    private String summary;

    private Integer approved;

    private LocalDateTime confirmedAt;

    private String resultCode;

    private Integer httpStatus;

    private Integer latencyMs;

    private LocalDateTime createdAt;
}
