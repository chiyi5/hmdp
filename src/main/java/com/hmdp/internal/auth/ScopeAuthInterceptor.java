package com.hmdp.internal.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmdp.internal.api.InternalApiResponse;
import com.hmdp.internal.api.InternalErrorCode;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;

/**
 * 内部接口 scope 校验（M3-02）。
 *
 * 规则：控制器方法必须标 @RequireScope；未标注一律 403（fail-closed）。
 */
public class ScopeAuthInterceptor implements HandlerInterceptor {

    private final ObjectMapper objectMapper;

    public ScopeAuthInterceptor(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws IOException {
        if (!(handler instanceof HandlerMethod)) {
            return true;
        }
        HandlerMethod method = (HandlerMethod) handler;
        RequireScope required = method.getMethodAnnotation(RequireScope.class);
        if (required == null) {
            required = method.getBeanType().getAnnotation(RequireScope.class);
        }
        if (required == null) {
            writeDenied(request, response, "内部接口未声明 scope，已拒绝", "SCOPE_MISSING");
            return false;
        }
        InternalPrincipal principal = InternalPrincipal.from(request);
        if (principal == null) {
            writeDenied(request, response, "缺少内部身份", "PRINCIPAL_MISSING");
            return false;
        }
        if (!principal.hasScope(required.value())) {
            writeDenied(request, response, "委托令牌 scope 不足：" + required.value(), "SCOPE_INSUFFICIENT");
            return false;
        }
        return true;
    }

    private void writeDenied(HttpServletRequest request, HttpServletResponse response,
                             String message, String denyCode) throws IOException {
        response.setStatus(403);
        response.setContentType("application/json;charset=UTF-8");
        response.setCharacterEncoding("UTF-8");
        response.setHeader("X-Internal-Deny", denyCode);
        request.setAttribute(com.hmdp.internal.audit.AuditAttributes.RESULT_CODE,
                InternalErrorCode.TOOL_UNAUTHORIZED.name());
        InternalApiResponse<Void> body = InternalApiResponse.error(
                InternalErrorCode.TOOL_UNAUTHORIZED, message,
                com.hmdp.mq.support.TraceContext.currentTraceId());
        response.getWriter().write(objectMapper.writeValueAsString(body));
        response.flushBuffer();
    }
}
