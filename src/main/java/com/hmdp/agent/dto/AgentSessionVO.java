package com.hmdp.agent.dto;

import com.hmdp.entity.AgentSession;
import lombok.Data;

import java.time.LocalDateTime;

/** 会话列表视图。 */
@Data
public class AgentSessionVO {

    private String sessionId;
    private String title;
    private LocalDateTime updatedAt;

    public static AgentSessionVO from(AgentSession session) {
        AgentSessionVO vo = new AgentSessionVO();
        vo.setSessionId(session.getSessionId());
        vo.setTitle(session.getTitle());
        vo.setUpdatedAt(session.getUpdatedAt());
        return vo;
    }
}
