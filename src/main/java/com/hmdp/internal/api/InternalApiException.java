package com.hmdp.internal.api;

import lombok.Getter;

/** 内部工具 API 的受控异常：携带错误码与给调用方的可读消息。 */
@Getter
public class InternalApiException extends RuntimeException {

    private final InternalErrorCode code;

    public InternalApiException(InternalErrorCode code, String message) {
        super(message);
        this.code = code;
    }
}
