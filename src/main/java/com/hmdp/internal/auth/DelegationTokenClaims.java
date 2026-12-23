package com.hmdp.internal.auth;

import lombok.AllArgsConstructor;
import lombok.Getter;

import java.time.Instant;
import java.util.List;

/** 委托令牌解析后的可信声明。userId 只从这里取，绝不从工具参数取。 */
@Getter
@AllArgsConstructor
public class DelegationTokenClaims {

    private final Long userId;
    private final String sessionId;
    private final List<String> scopes;
    private final String jti;
    private final Instant expiresAt;
    /** 交易绑定写令牌的可选约束：限制本次 resume 仅能执行用户确认的单一写动作。 */
    private final String boundActionId;
    private final String boundTool;
    private final Long boundTargetId;

    public DelegationTokenClaims(Long userId, String sessionId, List<String> scopes,
                                 String jti, Instant expiresAt) {
        this(userId, sessionId, scopes, jti, expiresAt, null, null, null);
    }
}
