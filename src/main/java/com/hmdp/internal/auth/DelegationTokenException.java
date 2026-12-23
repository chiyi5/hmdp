package com.hmdp.internal.auth;

import lombok.Getter;

/** 委托令牌校验失败原因；映射到 HTTP 401/403/503 由调用方决定。 */
@Getter
public class DelegationTokenException extends RuntimeException {

    public enum Reason {
        MISSING,
        MALFORMED,
        INVALID_SIGNATURE,
        EXPIRED,
        WRONG_ISSUER,
        WRONG_AUDIENCE,
        MISSING_SUBJECT,
        REVOKED,
        STORAGE_UNAVAILABLE
    }

    private final Reason reason;

    public DelegationTokenException(Reason reason, String message) {
        super(message);
        this.reason = reason;
    }

    public DelegationTokenException(Reason reason, String message, Throwable cause) {
        super(message, cause);
        this.reason = reason;
    }
}
