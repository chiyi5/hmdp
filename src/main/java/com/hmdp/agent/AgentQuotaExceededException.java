package com.hmdp.agent;

import lombok.Getter;

/** 每日 token 配额用尽（HTTP 429 + QUOTA_EXCEEDED）。 */
@Getter
public class AgentQuotaExceededException extends RuntimeException {

    private final String code;

    public AgentQuotaExceededException(String message) {
        super(message);
        this.code = "QUOTA_EXCEEDED";
    }
}
