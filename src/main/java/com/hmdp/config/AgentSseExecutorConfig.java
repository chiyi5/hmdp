package com.hmdp.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.ThreadPoolExecutor;

/**
 * BFF 处理 SSE 的有界线程池（M3-08）。
 *
 * 长连接不能占用 Tomcat 工作线程；队列满时拒绝而不是无限堆积，
 * 由调用方返回 503，避免拖垮业务 API。
 */
@Configuration
public class AgentSseExecutorConfig {

    @Value("${agent.sse.core-size:16}")
    private int coreSize;

    @Value("${agent.sse.max-size:64}")
    private int maxSize;

    @Value("${agent.sse.queue-capacity:200}")
    private int queueCapacity;

    @Bean(name = "agentSseExecutor", destroyMethod = "shutdown")
    public ThreadPoolTaskExecutor agentSseExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(coreSize);
        executor.setMaxPoolSize(maxSize);
        executor.setQueueCapacity(queueCapacity);
        executor.setThreadNamePrefix("agent-sse-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.initialize();
        return executor;
    }
}
