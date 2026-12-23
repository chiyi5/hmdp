package com.hmdp.config;

import cn.hutool.core.util.StrUtil;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * 管理端鉴权（M1-07）。
 *
 * 规则：
 * - 配置了 ADMIN_TOKEN 才开放 /admin/**；未配置时一律 403（fail-closed）；
 * - 请求头 X-Admin-Token 必须匹配，使用常量时间比较避免时序侧信道；
 * - X-Admin-User 仅用于审计记录，不参与鉴权。
 */
@Component
public class AdminAuthInterceptor implements HandlerInterceptor {

    @Value("${hmdp.admin.token:}")
    private String adminToken;

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws IOException {
        if (StrUtil.isBlank(adminToken)) {
            write(response, 403, "管理接口未启用：请先配置 ADMIN_TOKEN");
            return false;
        }
        String provided = request.getHeader("X-Admin-Token");
        if (provided == null || !constantTimeEquals(adminToken, provided)) {
            write(response, 401, "管理令牌无效");
            return false;
        }
        return true;
    }

    private boolean constantTimeEquals(String expected, String actual) {
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                actual.getBytes(StandardCharsets.UTF_8));
    }

    private void write(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"success\":false,\"errorMsg\":\"" + message + "\"}");
    }
}
