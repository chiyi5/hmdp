package com.hmdp.agent.dto;

import lombok.Data;

import javax.validation.constraints.NotBlank;
import javax.validation.constraints.Size;

/** BFF 对话请求（前端 → Java）。userId 来自 JWT，不接受请求体传入。 */
@Data
public class AgentChatRequest {

    @Size(max = 32, message = "sessionId 最长 32 个字符")
    private String sessionId;

    @NotBlank(message = "message 不能为空")
    @Size(max = 2000, message = "message 最长 2000 个字符")
    private String message;

    private AgentLocation location;

    @Size(max = 64, message = "clientMessageId 最长 64 个字符")
    private String clientMessageId;

    @Data
    public static class AgentLocation {
        private Double x;
        private Double y;
    }
}
