package com.hmdp.internal.api;

import org.springframework.stereotype.Component;

import java.util.regex.Pattern;

/** Idempotency-Key 解析与校验（M3-03/M3-06）。 */
@Component
public class IdempotencyKeyResolver {

    public static final String HEADER = "Idempotency-Key";
    private static final Pattern SAFE_KEY = Pattern.compile("[A-Za-z0-9._:-]{8,128}");

    public String require(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            throw new InternalApiException(InternalErrorCode.INVALID_ARGUMENT,
                    "写接口必须携带 " + HEADER);
        }
        String key = raw.trim();
        if (!SAFE_KEY.matcher(key).matches()) {
            throw new InternalApiException(InternalErrorCode.INVALID_ARGUMENT,
                    HEADER + " 只能包含字母、数字、._:-，长度 8-128");
        }
        return key;
    }
}
