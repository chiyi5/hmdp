package com.hmdp.config;

import com.hmdp.agent.AgentMetrics;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import javax.servlet.FilterChain;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;

/**
 * traceId 基线与采样控制（M0 / M7-08）：
 * 1. 优先透传上游（Nginx / Java BFF / MQ 消费入口）的 X-Trace-Id；
 * 2. 缺失或格式非法时本地生成；
 * 3. 写入 MDC 供日志模板使用，并回写响应头方便前端/排查时串联；
 * 4. M7-08：支持 trace 采样率控制，并对异常/5xx 请求强制 100% 采样落结构化错误日志与指标。
 */
@Slf4j
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class TraceIdFilter extends OncePerRequestFilter {

    public static final String HEADER_NAME = "X-Trace-Id";
    public static final String SAMPLED_HEADER_NAME = "X-Trace-Sampled";
    public static final String MDC_KEY = "traceId";

    private static final Pattern SAFE_TRACE_ID = Pattern.compile("[A-Za-z0-9._-]{8,64}");

    @Value("${hmdp.trace.sample-rate:1.0}")
    private double sampleRate = 1.0;

    @Autowired(required = false)
    private AgentMetrics agentMetrics;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String traceId = resolveTraceId(request.getHeader(HEADER_NAME));
        boolean sampled = shouldSample(sampleRate);
        MDC.put(MDC_KEY, traceId);
        response.setHeader(HEADER_NAME, traceId);
        response.setHeader(SAMPLED_HEADER_NAME, sampled ? "1" : "0");
        long startedAt = System.currentTimeMillis();
        if (sampled) {
            log.debug("request start {} {}", request.getMethod(), request.getRequestURI());
        }
        Throwable failure = null;
        try {
            chain.doFilter(request, response);
        } catch (Throwable ex) {
            failure = ex;
            throw ex;
        } finally {
            long durationMs = Math.max(0L, System.currentTimeMillis() - startedAt);
            int status = failure != null ? 500 : response.getStatus();
            if (agentMetrics != null) {
                agentMetrics.recordHttpRequest(status);
            }
            if (failure != null || status >= 500) {
                // 失败请求 100% 强制留痕，保障 1 分钟内通过 traceId 定位
                log.error("request_failed traceId={} method={} uri={} status={} durationMs={} error={}",
                        traceId, request.getMethod(), request.getRequestURI(), status, durationMs,
                        failure == null ? "HTTP_" + status : failure.getClass().getSimpleName());
            } else if (sampled) {
                log.debug("request end {} {} status={} durationMs={}",
                        request.getMethod(), request.getRequestURI(), status, durationMs);
            }
            MDC.remove(MDC_KEY);
        }
    }

    static boolean shouldSample(double rate) {
        if (rate >= 1.0) {
            return true;
        }
        if (rate <= 0.0) {
            return false;
        }
        return ThreadLocalRandom.current().nextDouble() < rate;
    }

    /** 规范化 traceId；不合法时生成 32 位无连字符 UUID。 */
    static String resolveTraceId(String incoming) {
        if (incoming != null) {
            String candidate = incoming.trim();
            if (SAFE_TRACE_ID.matcher(candidate).matches()) {
                return candidate;
            }
        }
        return UUID.randomUUID().toString().replace("-", "");
    }
}
