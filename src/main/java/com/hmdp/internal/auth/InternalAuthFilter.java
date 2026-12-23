package com.hmdp.internal.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmdp.internal.api.InternalApiResponse;
import com.hmdp.internal.api.InternalErrorCode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingRequestWrapper;

import javax.servlet.FilterChain;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;

/**
 * 内部工具入口鉴权（M3-02）。
 *
 * 只负责“身份与令牌”：验签、iss/aud/exp、jti 黑名单、sub 与显式 userId 一致性。
 * scope 在 MVC 层由 ScopeAuthInterceptor 按注解校验。
 * 失败直接写 JSON，不进入业务控制器；响应带 traceId 便于串联。
 */
@Slf4j
public class InternalAuthFilter extends OncePerRequestFilter {

    public static final String ATTRIBUTE_TOKEN = "hmdp.internal.token";
    public static final String ATTRIBUTE_DENY_CODE = "hmdp.internal.denyCode";

    private final DelegationTokenService tokenService;
    private final ObjectMapper objectMapper;

    public InternalAuthFilter(DelegationTokenService tokenService, ObjectMapper objectMapper) {
        this.tokenService = tokenService;
        this.objectMapper = objectMapper;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String authorization = request.getHeader("Authorization");
        String token = null;
        if (authorization != null && authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
            token = authorization.substring(7).trim();
        }

        DelegationTokenClaims claims;
        try {
            claims = tokenService.verify(token);
        } catch (DelegationTokenException e) {
            InternalErrorCode code = e.getReason() == DelegationTokenException.Reason.STORAGE_UNAVAILABLE
                    ? InternalErrorCode.AGENT_UNAVAILABLE : InternalErrorCode.UNAUTHORIZED;
            log.warn("内部鉴权失败 traceId={} reason={} message={}",
                    com.hmdp.mq.support.TraceContext.currentTraceId(), e.getReason(), e.getMessage());
            writeDenied(response, code, "内部令牌校验失败：" + e.getReason(), e.getReason().name());
            return;
        }

        String requestedUserId = firstNonBlank(request.getParameter("userId"), request.getHeader("X-User-Id"));
        if (requestedUserId != null && !requestedUserId.equals(String.valueOf(claims.getUserId()))) {
            log.warn("内部鉴权越权 traceId={} sub={} requested={}",
                    com.hmdp.mq.support.TraceContext.currentTraceId(), claims.getUserId(), requestedUserId);
            writeDenied(response, InternalErrorCode.FORBIDDEN, "不能访问其他用户的数据", "USER_MISMATCH");
            return;
        }

        InternalPrincipal principal = new InternalPrincipal(
                claims.getUserId(), claims.getSessionId(), claims.getScopes(), claims.getJti(),
                claims.getBoundActionId(), claims.getBoundTool(), claims.getBoundTargetId());
        principal.store(request);
        request.setAttribute(ATTRIBUTE_TOKEN, token);

        // 审计需要读取请求体；包装后由控制器消费时自动缓存
        HttpServletRequest wrapped = request instanceof ContentCachingRequestWrapper
                ? request : new ContentCachingRequestWrapper(request);
        chain.doFilter(wrapped, response);
    }

    private String firstNonBlank(String first, String second) {
        if (first != null && !first.trim().isEmpty()) {
            return first.trim();
        }
        return second != null && !second.trim().isEmpty() ? second.trim() : null;
    }

    private void writeDenied(HttpServletResponse response, InternalErrorCode code, String message,
                             String denyCode) throws IOException {
        response.setStatus(code.getHttpStatus());
        response.setContentType("application/json;charset=UTF-8");
        response.setCharacterEncoding("UTF-8");
        response.setHeader("X-Internal-Deny", denyCode);
        InternalApiResponse<Void> body = InternalApiResponse.error(code, message,
                com.hmdp.mq.support.TraceContext.currentTraceId());
        response.getWriter().write(objectMapper.writeValueAsString(body));
        response.flushBuffer();
    }
}
