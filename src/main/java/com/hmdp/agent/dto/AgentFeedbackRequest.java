package com.hmdp.agent.dto;

import lombok.Data;

import javax.validation.constraints.NotBlank;
import javax.validation.constraints.NotNull;
import javax.validation.constraints.Size;

/** 聊天页回答点赞/点踩请求（POST /agent/feedback）。 */
@Data
public class AgentFeedbackRequest {

    @NotBlank(message = "sessionId 不能为空")
    @Size(max = 32)
    private String sessionId;

    @NotBlank(message = "messageId 不能为空")
    @Size(max = 40)
    private String messageId;

    @NotNull(message = "rating 不能为空")
    private Integer rating;

    @Size(max = 255)
    private String comment;
}
