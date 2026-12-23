package com.hmdp.agent.dto;

import lombok.Data;

import javax.validation.constraints.NotBlank;
import javax.validation.constraints.NotNull;
import javax.validation.constraints.Size;

/** 前端提交的写操作确认/取消请求（POST /agent/chat/resume）。 */
@Data
public class AgentResumeRequest {

    @NotBlank(message = "sessionId 不能为空")
    @Size(max = 64, message = "sessionId 过长")
    private String sessionId;

    @NotBlank(message = "actionId 不能为空")
    @Size(max = 64, message = "actionId 过长")
    private String actionId;

    @NotNull(message = "approved 不能为空")
    private Boolean approved;
}
