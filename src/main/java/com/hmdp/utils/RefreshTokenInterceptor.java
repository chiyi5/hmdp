package com.hmdp.utils;

import cn.hutool.core.util.StrUtil;
import com.hmdp.dto.UserDTO;
import org.springframework.web.servlet.HandlerInterceptor;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

/**
 * JWT 刷新 token 拦截器：解析 access token，若过期则用 refresh token 无感续签。
 * 位于 order=0，先于登录校验拦截器执行。
 */
public class RefreshTokenInterceptor implements HandlerInterceptor {

    private final JwtUtil jwtUtil;
    private final DeviceSessionService deviceSessionService;

    public RefreshTokenInterceptor(JwtUtil jwtUtil, DeviceSessionService deviceSessionService) {
        this.jwtUtil = jwtUtil;
        this.deviceSessionService = deviceSessionService;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        String authorization = request.getHeader("authorization");
        String accessToken = null;
        if (StrUtil.isNotBlank(authorization)) {
            // 兼容前端直接裸 token 与标准 Bearer 两种写法
            accessToken = authorization.startsWith("Bearer ") ? authorization.substring(7) : authorization;
        }

        JwtUtil.Claims claims = jwtUtil.parse(accessToken);
        if (claims != null && jwtUtil.isAccess(claims)
                && !deviceSessionService.isBlacklisted(claims.getJti())
                && deviceSessionService.isDeviceActive(String.valueOf(claims.getUserId()), claims.getDeviceId())) {
            UserHolder.saveUser(toUserDTO(claims));
            return true;
        }

        // access token 缺失/过期/被拉黑：尝试用 refresh token 无感刷新
        String refreshToken = request.getHeader("refresh-token");
        if (StrUtil.isNotBlank(refreshToken)) {
            JwtUtil.Claims refreshClaims = jwtUtil.parse(refreshToken);
            if (refreshClaims != null && jwtUtil.isRefresh(refreshClaims)
                    && !deviceSessionService.isBlacklisted(refreshClaims.getJti())
                    && deviceSessionService.isDeviceActive(String.valueOf(refreshClaims.getUserId()), refreshClaims.getDeviceId())) {
                String newAccess = jwtUtil.createAccessToken(
                        refreshClaims.getUserId(), refreshClaims.getDeviceId(),
                        refreshClaims.getNickName(), refreshClaims.getIcon());
                response.setHeader("authorization", "Bearer " + newAccess);
                deviceSessionService.refreshToken(String.valueOf(refreshClaims.getUserId()), refreshClaims.getDeviceId());
                UserHolder.saveUser(toUserDTO(refreshClaims));
                return true;
            }
        }
        return true;
    }

    private UserDTO toUserDTO(JwtUtil.Claims claims) {
        UserDTO dto = new UserDTO();
        dto.setId(claims.getUserId());
        dto.setNickName(claims.getNickName());
        dto.setIcon(claims.getIcon());
        return dto;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
        UserHolder.removeUser();
    }
}
