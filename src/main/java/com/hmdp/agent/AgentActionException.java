package com.hmdp.agent;

import lombok.Getter;

/** 写操作确认/恢复状态异常（403 越权 / 409 重复确认 / 410 已过期）。 */
@Getter
public class AgentActionException extends RuntimeException {

    private final String code;
    private final int httpStatus;

    public AgentActionException(String code, int httpStatus, String message) {
        super(message);
        this.code = code;
        this.httpStatus = httpStatus;
    }

    public static AgentActionException expired() {
        return new AgentActionException("ACTION_EXPIRED", 410, "确认已过期，请重新发起");
    }

    public static AgentActionException conflict() {
        return new AgentActionException("ACTION_CONFLICT", 409, "该操作已处理，请勿重复确认");
    }

    public static AgentActionException forbidden() {
        return new AgentActionException("FORBIDDEN", 403, "无权操作该确认请求");
    }
}
