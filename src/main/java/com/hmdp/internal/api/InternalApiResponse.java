package com.hmdp.internal.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 内部工具 API 统一响应：code 为字符串错误码（设计文档 5.4），HTTP 状态单独表达。 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.ALWAYS)
public class InternalApiResponse<T> {

    public static final String OK = "OK";

    private String code;
    private String message;
    private T data;
    private String traceId;

    public static <T> InternalApiResponse<T> ok(T data, String traceId) {
        return new InternalApiResponse<>(OK, "success", data, traceId);
    }

    public static <T> InternalApiResponse<T> business(String code, String message, T data, String traceId) {
        return new InternalApiResponse<>(code, message, data, traceId);
    }

    public static <T> InternalApiResponse<T> error(InternalErrorCode code, String message, String traceId) {
        return new InternalApiResponse<>(code.name(), message, null, traceId);
    }
}
