package com.hmdp.internal.auth;

import lombok.AllArgsConstructor;
import lombok.Getter;

import javax.servlet.http.HttpServletRequest;
import java.util.List;

/** 通过委托令牌校验后放入 request attribute 的调用方身份。 */
@Getter
@AllArgsConstructor
public class InternalPrincipal {

    public static final String ATTR = InternalPrincipal.class.getName();

    private final Long userId;
    private final String sessionId;
    private final List<String> scopes;
    private final String jti;
    private final String boundActionId;
    private final String boundTool;
    private final Long boundTargetId;

    public InternalPrincipal(Long userId, String sessionId, List<String> scopes, String jti) {
        this(userId, sessionId, scopes, jti, null, null, null);
    }

    public boolean isWriteBound() {
        return boundActionId != null || boundTool != null || boundTargetId != null;
    }

    public boolean hasScope(String scope) {
        return scopes != null && scopes.contains(scope);
    }

    public static InternalPrincipal from(HttpServletRequest request) {
        Object value = request.getAttribute(ATTR);
        return value instanceof InternalPrincipal ? (InternalPrincipal) value : null;
    }

    public void store(HttpServletRequest request) {
        request.setAttribute(ATTR, this);
    }
}
