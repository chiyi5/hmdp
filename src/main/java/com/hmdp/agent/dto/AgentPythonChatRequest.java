package com.hmdp.agent.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;

/** Java BFF → Python /v1/chat/stream 的请求体；委托令牌只在这次调用内有效。 */
@Data
@JsonInclude(JsonInclude.Include.NON_NULL)
public class AgentPythonChatRequest {

    private Long userId;
    private String sessionId;
    private String message;
    private String traceId;
    private AgentChatRequest.AgentLocation location;
    private String clientMessageId;
    private String delegationToken;
}
