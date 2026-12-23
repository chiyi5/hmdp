package com.hmdp.agent.dto;

import lombok.Data;

/** Java BFF 转发给 Python /v1/chat/resume 的请求体。 */
@Data
public class AgentPythonResumeRequest {

    private Long userId;
    private String sessionId;
    private String actionId;
    private Boolean approved;
    private String confirmedAt;
    private String traceId;
    private String delegationToken;
}
