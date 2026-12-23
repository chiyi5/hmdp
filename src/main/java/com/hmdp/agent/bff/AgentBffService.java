package com.hmdp.agent.bff;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmdp.internal.auth.DelegationTokenService;
import com.hmdp.mq.support.TraceContext;
import io.netty.channel.ChannelOption;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;

import javax.annotation.PostConstruct;
import javax.annotation.Resource;
import java.net.ConnectException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeoutException;

/**
 * Java BFF → Python Agent 的流式客户端（M3-08）。
 *
 * 只做“可信转发”：委托令牌、用户/会话/trace 上下文、内网 HMAC 签名、超时与错误映射。
 * 不解析模型内容，避免 BFF 与 Agent 两层逻辑互相甩锅。
 */
@Slf4j
@Service
public class AgentBffService {

    private static final ParameterizedTypeReference<ServerSentEvent<String>> SSE_TYPE =
            new ParameterizedTypeReference<ServerSentEvent<String>>() {
            };

    @Value("${agent.base-url}")
    private String baseUrl;

    @Value("${agent.internal-token:}")
    private String internalToken;

    @Value("${agent.connect-timeout-ms:300}")
    private int connectTimeoutMs;

    @Value("${agent.chat-path:/v1/chat/stream}")
    private String chatPath;

    @Value("${agent.resume-path:/v1/chat/resume}")
    private String resumePath = "/v1/chat/resume";

    @Value("${agent.chat-timeout-seconds:300}")
    private long chatTimeoutSeconds;

    @Resource
    private ObjectMapper objectMapper;

    @Resource
    private DelegationTokenService delegationTokenService;

    private static final long HEALTH_CACHE_TTL_MS = 3_000L;

    private WebClient webClient;
    private volatile long lastHealthCheckMs = 0L;
    private volatile boolean lastHealthStatus = false;

    @PostConstruct
    public void init() {
        HttpClient httpClient = HttpClient.create()
                .tcpConfiguration(tcp -> tcp.option(ChannelOption.CONNECT_TIMEOUT_MILLIS,
                        Integer.valueOf(connectTimeoutMs)))
                // SSE 的 responseTimeout 不能沿用工具读超时（1.5s）：
                // 模型首包超过 1.5s 会被 Netty 当成 ReadTimeout 直接断开。
                .responseTimeout(Duration.ofSeconds(Math.max(10, chatTimeoutSeconds)));
        this.webClient = WebClient.builder()
                .baseUrl(baseUrl)
                .clientConnector(new ReactorClientHttpConnector(httpClient))
                .build();
    }

    /**
     * 建立 SSE 前的快速探活（M7-07 优化：3s 健康缓存 + 单飞探活 + 直连无代理 + shallow=1 避免 Java↔Python 双向互查风暴）。
     */
    public boolean isHealthy() {
        long now = System.currentTimeMillis();
        if (lastHealthStatus && (now - lastHealthCheckMs) < HEALTH_CACHE_TTL_MS) {
            return true;
        }
        synchronized (this) {
            now = System.currentTimeMillis();
            if (lastHealthStatus && (now - lastHealthCheckMs) < HEALTH_CACHE_TTL_MS) {
                return true;
            }
            boolean ok = probeHealthOnce();
            lastHealthStatus = ok;
            lastHealthCheckMs = System.currentTimeMillis();
            return ok;
        }
    }

    private boolean probeHealthOnce() {
        java.net.HttpURLConnection connection = null;
        try {
            String url = baseUrl.replaceAll("/+$", "") + "/health?shallow=1";
            connection = (java.net.HttpURLConnection) new java.net.URL(url).openConnection(java.net.Proxy.NO_PROXY);
            connection.setConnectTimeout(1500);
            connection.setReadTimeout(1500);
            connection.setRequestMethod("GET");
            return connection.getResponseCode() == 200;
        } catch (Exception e) {
            log.warn("Python Agent 探活失败：{}", e.getClass().getSimpleName());
            return false;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    public Flux<AgentStreamEvent> streamChat(Long userId, String sessionId,
                                             DelegationTokenService.IssuedToken issued,
                                             String traceId, Object chatRequest) {
        return doStream(chatPath, userId, sessionId, issued.getToken(), traceId, chatRequest)
                .doFinally(signal -> revokeQuietly(issued));
    }

    /** 测试/内部复用：直接传入令牌字符串，不负责撤销。 */
    public Flux<AgentStreamEvent> streamChat(Long userId, String sessionId, String delegationToken,
                                             String traceId, Object chatRequest) {
        return doStream(chatPath, userId, sessionId, delegationToken, traceId, chatRequest);
    }

    /** 恢复被 interrupt() 暂停的写操作图（M6-07）。 */
    public Flux<AgentStreamEvent> streamResume(Long userId, String sessionId,
                                               DelegationTokenService.IssuedToken issued,
                                               String traceId, Object resumeRequest) {
        String path = (resumePath == null || resumePath.isEmpty()) ? "/v1/chat/resume" : resumePath;
        return doStream(path, userId, sessionId, issued.getToken(), traceId, resumeRequest)
                .doFinally(signal -> revokeQuietly(issued));
    }

    /** 删除会话时同步清理 Python checkpointer 状态（M6-11）。 */
    public boolean deleteCheckpoint(Long userId, String sessionId, String traceId) {
        String path = "/internal/sessions/" + userId + "/" + sessionId + "/checkpoint";
        String effectiveTraceId = traceId == null || traceId.isEmpty() ? TraceContext.currentTraceId() : traceId;
        try {
            Map<String, String> signatureHeaders = InternalHmacSigner.sign(internalToken, "DELETE", path, "");
            webClient.delete()
                    .uri(path)
                    .header("X-Trace-Id", effectiveTraceId)
                    .header("X-Session-Id", sessionId == null ? "" : sessionId)
                    .header("X-User-Id", String.valueOf(userId))
                    .headers(headers -> signatureHeaders.forEach(headers::set))
                    .retrieve()
                    .toBodilessEntity()
                    .timeout(Duration.ofSeconds(3))
                    .block();
            return true;
        } catch (Exception e) {
            log.warn("清理 Python checkpoint 失败 userId={} sessionId={} error={}",
                    userId, sessionId, e.getMessage());
            return false;
        }
    }

    private Flux<AgentStreamEvent> doStream(String targetPath, Long userId, String sessionId,
                                            String delegationToken, String traceId, Object requestBody) {
        String body;
        Map<String, String> signatureHeaders;
        try {
            body = objectMapper.writeValueAsString(requestBody);
            signatureHeaders = InternalHmacSigner.sign(internalToken, "POST", targetPath, body);
        } catch (AgentCallException e) {
            return Flux.error(e);
        } catch (Exception e) {
            return Flux.error(new AgentCallException("AGENT_UNAVAILABLE", 500, false,
                    "对话请求序列化失败", e));
        }

        String effectiveTraceId = traceId == null || traceId.isEmpty() ? TraceContext.currentTraceId() : traceId;
        return webClient.post()
                .uri(targetPath)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.TEXT_EVENT_STREAM)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + delegationToken)
                .header("X-Trace-Id", effectiveTraceId)
                .header("X-Session-Id", sessionId == null ? "" : sessionId)
                .header("X-User-Id", String.valueOf(userId))
                .headers(headers -> signatureHeaders.forEach(headers::set))
                .bodyValue(body)
                .retrieve()
                .onStatus(HttpStatus::isError, response -> response.bodyToMono(String.class)
                        .defaultIfEmpty("")
                        .map(errorBody -> mapHttpError(response.statusCode().value(), errorBody)))
                .bodyToFlux(SSE_TYPE)
                .map(event -> new AgentStreamEvent(event.event(), event.data(), event.id()))
                .timeout(Duration.ofSeconds(chatTimeoutSeconds))
                .onErrorMap(TimeoutException.class, error -> new AgentCallException(
                        "AGENT_UNAVAILABLE", 504, true, "Agent 响应超时"))
                .onErrorMap(WebClientException.class, error -> mapTransportError(error))
                .onErrorMap(error -> !(error instanceof AgentCallException), error -> new AgentCallException(
                        "AGENT_UNAVAILABLE", 503, true,
                        "Python Agent 请求失败：" + error.getClass().getSimpleName(), error))
                .doOnCancel(() -> log.info("BFF 取消上游 SSE traceId={} sessionId={}", effectiveTraceId, sessionId))
                .doOnError(error -> log.warn("BFF SSE 失败 traceId={} sessionId={} error={}",
                        effectiveTraceId, sessionId, error.toString()));
    }

    private Throwable mapHttpError(int status, String body) {
        if (status == 429) {
            return new AgentCallException("RATE_LIMITED", 429, true, "Agent 触发限流", null);
        }
        if (status == 401 || status == 403) {
            return new AgentCallException("AGENT_UNAVAILABLE", 503, false,
                    "BFF 内网签名被 Python 拒绝（检查 AGENT_INTERNAL_TOKEN）");
        }
        return new AgentCallException("AGENT_UNAVAILABLE", 503, true,
                "Python Agent 返回 " + status + "：" + trim(body));
    }

    private Throwable mapTransportError(WebClientException error) {
        Throwable cause = error.getCause();
        if (cause instanceof ConnectException
                || cause != null && cause.getClass().getSimpleName().contains("Connect")) {
            return new AgentCallException("AGENT_UNAVAILABLE", 503, true,
                    "Python Agent 不可用（连接失败）", error);
        }
        return new AgentCallException("AGENT_UNAVAILABLE", 503, true,
                "Python Agent 请求失败：" + error.getMessage(), error);
    }

    private void revokeQuietly(DelegationTokenService.IssuedToken issued) {
        try {
            delegationTokenService.revoke(issued.getJti(), issued.getExpiresAt());
        } catch (RuntimeException e) {
            log.warn("撤销委托令牌失败 jti={}", issued.getJti(), e);
        }
    }

    private String trim(String body) {
        if (body == null) {
            return "";
        }
        String text = body.replaceAll("\\s+", " ").trim();
        return text.length() > 200 ? text.substring(0, 200) + "..." : text;
    }
}
