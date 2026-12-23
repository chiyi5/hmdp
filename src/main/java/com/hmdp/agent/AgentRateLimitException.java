package com.hmdp.agent;

import lombok.Getter;

/** 用户级对话限流（M4-13 最小实现，M6-08 再补配额与每日 token）。 */
@Getter
public class AgentRateLimitException extends RuntimeException {

    public AgentRateLimitException() {
        super("对话太频繁，请稍后再试");
    }

    public AgentRateLimitException(String message) {
        super(message == null || message.trim().isEmpty() ? "对话太频繁，请稍后再试" : message);
    }
}
