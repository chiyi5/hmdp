package com.hmdp.agent;

import lombok.Getter;

/** BFF 会话越权（M4-13/14）：用户访问不属于自己的 sessionId。 */
@Getter
public class AgentForbiddenException extends RuntimeException {

    private final Long userId;
    private final String sessionId;

    public AgentForbiddenException(Long userId, String sessionId) {
        super("无权访问该会话");
        this.userId = userId;
        this.sessionId = sessionId;
    }
}
