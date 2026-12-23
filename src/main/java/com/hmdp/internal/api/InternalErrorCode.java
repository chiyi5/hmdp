package com.hmdp.internal.api;

import lombok.Getter;

/**
 * 内部工具 API 错误码（设计文档 5.4 + M3 新增）。
 *
 * 业务性拒绝（库存不足、重复领取）使用 HTTP 200 + 明确 code，
 * 与“系统错误/越权”区分开，避免 Python 把它们当成可重试故障。
 */
@Getter
public enum InternalErrorCode {

    OK(200),
    INVALID_ARGUMENT(400),
    UNAUTHORIZED(401),
    FORBIDDEN(403),
    TOOL_UNAUTHORIZED(403),
    NOT_FOUND(404),
    ORDER_NOT_FOUND(404),
    VOUCHER_NOT_FOUND(404),
    ACTION_CONFLICT(409),
    ACTION_EXPIRED(410),
    RATE_LIMITED(429),
    QUOTA_EXCEEDED(429),
    AGENT_UNAVAILABLE(503),
    LLM_RATE_LIMITED(503),
    SECKILL_QUEUE_FULL(503),
    TOOL_TIMEOUT(504),
    LLM_TIMEOUT(504),
    INTERNAL_ERROR(500),

    // 业务性拒绝：HTTP 200，调用方不应盲目重试
    VOUCHER_NOT_CLAIMABLE(200),
    VOUCHER_ALREADY_CLAIMED(200),
    VOUCHER_IS_SECKILL(200),
    SECKILL_SOLD_OUT(200),
    SECKILL_DUPLICATE(200),
    BUSINESS_REJECTED(200),
    OUT_OF_SCOPE(200);

    private final int httpStatus;

    InternalErrorCode(int httpStatus) {
        this.httpStatus = httpStatus;
    }
}
