package com.hmdp.agent.dto;

import com.hmdp.entity.AgentMessage;
import lombok.Data;

import java.time.LocalDateTime;

/** 历史消息视图；不暴露 userId 等内部字段。 */
@Data
public class AgentMessageVO {

    private String messageId;
    private String role;
    private String content;
    private LocalDateTime createdAt;

    public static AgentMessageVO from(AgentMessage message) {
        AgentMessageVO vo = new AgentMessageVO();
        vo.setMessageId(message.getMessageId());
        vo.setRole(message.getRole());
        vo.setContent(message.getContent());
        vo.setCreatedAt(message.getCreatedAt());
        return vo;
    }
}
