package com.hmdp.agent;

import lombok.Getter;

/** Python Agent 不可用：BFF 在建立 SSE 前快速失败为 503。 */
@Getter
public class AgentUnavailableException extends RuntimeException {

    public AgentUnavailableException(String message) {
        super(message);
    }
}
