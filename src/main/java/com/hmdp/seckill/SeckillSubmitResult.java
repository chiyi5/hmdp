package com.hmdp.seckill;

import lombok.Getter;

/** 接单阶段返回：HTTP 语义与业务状态分离，避免前端把“已排队”当成“已成功”。 */
@Getter
public class SeckillSubmitResult {

    private final int httpStatus;
    private final boolean accepted;
    private final String requestId;
    private final String status;
    private final String statusText;
    private final String message;

    private SeckillSubmitResult(int httpStatus, boolean accepted, String requestId,
                                String status, String statusText, String message) {
        this.httpStatus = httpStatus;
        this.accepted = accepted;
        this.requestId = requestId;
        this.status = status;
        this.statusText = statusText;
        this.message = message;
    }

    public static SeckillSubmitResult accepted(String requestId, SeckillRequestStatus status) {
        return new SeckillSubmitResult(202, true, requestId, status.name(), status.text(), status.text());
    }

    public static SeckillSubmitResult rejected(int httpStatus, String message) {
        return new SeckillSubmitResult(httpStatus, false, null, null, null, message);
    }
}
