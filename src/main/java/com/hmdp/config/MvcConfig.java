package com.hmdp.config;

import com.hmdp.internal.audit.AgentAuditInterceptor;
import com.hmdp.internal.auth.ScopeAuthInterceptor;
import com.hmdp.utils.LoginInterceptor;
import com.hmdp.utils.RefreshTokenInterceptor;
import com.hmdp.utils.JwtUtil;
import com.hmdp.utils.DeviceSessionService;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import javax.annotation.Resource;

@Configuration
public class MvcConfig implements WebMvcConfigurer {
    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Resource
    private JwtUtil jwtUtil;

    @Resource
    private DeviceSessionService deviceSessionService;

    @Resource
    private AdminAuthInterceptor adminAuthInterceptor;

    @Resource
    private AgentAuditInterceptor agentAuditInterceptor;

    @Resource
    private ScopeAuthInterceptor scopeAuthInterceptor;

    @Override
    public void addInterceptors(InterceptorRegistry registry) {

        // 管理接口只看 ADMIN_TOKEN，不要求用户登录
        registry.addInterceptor(adminAuthInterceptor)
                .addPathPatterns("/admin/**")
                .order(-1);

        // 内部工具 API：先用委托令牌鉴权（InternalAuthFilter），再审计、再按注解校验 scope。
        // 审计在 scope 之前，保证被拒绝的越权调用也能留下记录。
        registry.addInterceptor(agentAuditInterceptor)
                .addPathPatterns("/internal/agent/**")
                .order(-3);
        registry.addInterceptor(scopeAuthInterceptor)
                .addPathPatterns("/internal/agent/**")
                .order(-2);

        registry.addInterceptor(new LoginInterceptor())
                .excludePathPatterns(
                        "/",
                        "/shop/**",
                        "/voucher/**",
                        "/upload/**",
                        "/shop-type/**",
                        "/user/code",
                        "/user/login",
                        "/user/refresh",
                        "/blog/hot",
                        "/stats/**",
                        // 内部工具只认委托令牌，不能要求用户 access token
                        "/internal/agent/**",
                        // 健康检查与错误页不应要求登录，否则 G0 的 /actuator/health 会返回 401
                        "/actuator/**",
                        "/admin/**",
                        "/error"
                ).order(1);
        registry.addInterceptor(new RefreshTokenInterceptor(jwtUtil, deviceSessionService)).addPathPatterns("/**").order(0);
    }
}
