package com.hmdp.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.experimental.Accessors;

import java.io.Serializable;
import java.time.LocalDateTime;

/** Agent 会话消息（M4-14）。 */
@Data
@EqualsAndHashCode(callSuper = false)
@Accessors(chain = true)
@TableName("tb_agent_message")
public class AgentMessage implements Serializable {

    private static final long serialVersionUID = 1L;

    public static final String ROLE_USER = "user";
    public static final String ROLE_ASSISTANT = "assistant";
    public static final String ROLE_SYSTEM = "system";

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    private String messageId;

    private String sessionId;

    private Long userId;

    private String role;

    private String content;

    private String citations;

    private Integer tokenIn;

    private Integer tokenOut;

    private LocalDateTime createdAt;
}
