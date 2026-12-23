package com.hmdp.agent.bff;

import lombok.Getter;

/** BFF → Python 调用失败；携带可映射到设计文档 5.4 的错误码。 */
@Getter
public class AgentCallException extends RuntimeException {

    private final String code;
    private final int httpStatus;
    private final boolean retryable;

    public AgentCallException(String code, int httpStatus, boolean retryable, String message) {
        super(message);
        this.code = code;
        this.httpStatus = httpStatus;
        this.retryable = retryable;
    }

    public AgentCallException(String code, int httpStatus, boolean retryable, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
        this.httpStatus = httpStatus;
        this.retryable = retryable;
    }
}
