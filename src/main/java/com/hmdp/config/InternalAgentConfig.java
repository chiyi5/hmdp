package com.hmdp.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmdp.agent.AgentMetrics;
import com.hmdp.internal.audit.AgentAuditInterceptor;
import com.hmdp.internal.audit.AgentAuditService;
import com.hmdp.internal.audit.AuditArgsSummarizer;
import com.hmdp.internal.audit.ToolNameResolver;
import com.hmdp.internal.auth.DelegationTokenService;
import com.hmdp.internal.auth.InternalAuthFilter;
import com.hmdp.internal.auth.ScopeAuthInterceptor;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

/**
 * 内部工具 API 的 filter / interceptor 装配（M3-02/07）。
 *
 * 顺序：
 * 1. TraceIdFilter（全局，写 MDC）
 * 2. InternalAuthFilter（身份与令牌）
 * 3. AgentAuditInterceptor（先记录开始时间，保证被 scope 拒绝也能留痕）
 * 4. ScopeAuthInterceptor（按注解校验权限）
 */
@Configuration
public class InternalAgentConfig {

    @Bean
    public FilterRegistrationBean<InternalAuthFilter> internalAuthFilter(
            DelegationTokenService tokenService, ObjectMapper objectMapper) {
        FilterRegistrationBean<InternalAuthFilter> registration = new FilterRegistrationBean<>();
        registration.setFilter(new InternalAuthFilter(tokenService, objectMapper));
        registration.addUrlPatterns("/internal/agent/*");
        registration.setName("internalAuthFilter");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 10);
        return registration;
    }

    @Bean
    public AgentAuditInterceptor agentAuditInterceptor(AgentAuditService auditService,
                                                       AuditArgsSummarizer summarizer,
                                                       ToolNameResolver toolNameResolver,
                                                       AgentMetrics agentMetrics) {
        return new AgentAuditInterceptor(auditService, summarizer, toolNameResolver, agentMetrics);
    }

    @Bean
    public ScopeAuthInterceptor scopeAuthInterceptor(ObjectMapper objectMapper) {
        return new ScopeAuthInterceptor(objectMapper);
    }
}
