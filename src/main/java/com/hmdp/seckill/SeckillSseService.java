package com.hmdp.seckill;

import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import javax.annotation.PreDestroy;
import javax.annotation.Resource;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 结果 SSE（M2-11）。
 * 每 500ms 推一次状态，终态或 60 秒后关闭；客户端断开时 send 抛异常并结束。
 */
@Service
public class SeckillSseService {

    private static final int MAX_TICKS = 120;

    private final ScheduledExecutorService executor = Executors.newScheduledThreadPool(2, runnable -> {
        Thread thread = new Thread(runnable, "seckill-sse");
        thread.setDaemon(true);
        return thread;
    });

    @Resource
    private SeckillResultService resultService;

    public SseEmitter stream(String requestId, Long userId) {
        SseEmitter emitter = new SseEmitter(65_000L);
        poll(emitter, requestId, userId, new AtomicInteger());
        return emitter;
    }

    private void poll(SseEmitter emitter, String requestId, Long userId, AtomicInteger ticks) {
        executor.schedule(() -> {
            try {
                SeckillResultVO result = resultService.query(requestId, userId);
                if (result == null) {
                    emitter.send(SseEmitter.event().name("error").data("请求不存在或已过期"));
                    emitter.complete();
                    return;
                }
                emitter.send(SseEmitter.event().name("status").data(result));
                if (result.isTerminal() || ticks.incrementAndGet() >= MAX_TICKS) {
                    emitter.complete();
                    return;
                }
                poll(emitter, requestId, userId, ticks);
            } catch (Exception e) {
                try {
                    emitter.completeWithError(e);
                } catch (Exception ignore) {
                    // 客户端已断开
                }
            }
        }, ticks.get() == 0 ? 0 : 500, TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }
}
