package com.hmdp.internal.rag;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmdp.agent.bff.AgentCallException;
import com.hmdp.agent.bff.InternalHmacSigner;
import com.hmdp.internal.auth.DelegationTokenService;
import com.hmdp.mq.support.TraceContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import javax.annotation.PostConstruct;
import javax.annotation.Resource;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Java → Python RAG 同步客户端（M5-11 / M5-12）。
 *
 * 与 BFF 调 Agent 一样使用 HMAC 签名；额外携带一个只含 tools:read + rag:sync 的服务令牌，
 * 让 Python 能回调 M5-02 拉取文档与回写索引状态，而不需要用户身份。
 */
@Slf4j
@Component
public class RagSyncClient {

    private static final String SYNC_PATH = "/internal/rag/sync";
    private static final String REBUILD_PATH = "/internal/rag/rebuild";
    private static final long SERVICE_USER_ID = 0L;

    @Value("${agent.base-url}")
    private String baseUrl;

    @Value("${agent.internal-token:}")
    private String internalToken;

    @Value("${agent.rag-timeout-seconds:60}")
    private long ragTimeoutSeconds;

    @Resource
    private DelegationTokenService delegationTokenService;

    @Resource
    private ObjectMapper objectMapper;

    private WebClient webClient;

    @PostConstruct
    public void init() {
        this.webClient = WebClient.builder().baseUrl(baseUrl).build();
    }

    public void sync(String docType, Long sourceId, String op) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("docType", docType);
        body.put("sourceId", sourceId);
        body.put("op", op);
        body.put("traceId", TraceContext.currentTraceId());
        body.put("delegationToken", serviceToken());
        post(SYNC_PATH, body);
    }

    public Map<String, Object> rebuild() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("traceId", TraceContext.currentTraceId());
        body.put("delegationToken", serviceToken());
        return post(REBUILD_PATH, body);
    }

    private String serviceToken() {
        return delegationTokenService.issue(
                SERVICE_USER_ID,
                "rag-service",
                Arrays.asList(DelegationTokenService.SCOPE_READ, DelegationTokenService.SCOPE_RAG)
        ).getToken();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> post(String path, Map<String, Object> body) {
        String json;
        try {
            json = objectMapper.writeValueAsString(body);
        } catch (Exception e) {
            throw new AgentCallException("AGENT_UNAVAILABLE", 503, false, "RAG 请求序列化失败");
        }
        Map<String, String> headers = InternalHmacSigner.sign(internalToken, "POST", path, json);
        try {
            Map<String, Object> response = webClient.post()
                    .uri(path)
                    .contentType(MediaType.APPLICATION_JSON)
                    .headers(httpHeaders -> headers.forEach(httpHeaders::set))
                    .bodyValue(json)
                    .retrieve()
                    .onStatus(status -> status.isError(), resp -> resp.bodyToMono(String.class)
                            .defaultIfEmpty("")
                            .flatMap(text -> Mono.error(new AgentCallException(
                                    "RAG_SYNC_FAILED", 503, true, "Python RAG 接口返回 " + text))))
                    .bodyToMono(Map.class)
                    .block(Duration.ofSeconds(Math.max(5, ragTimeoutSeconds)));
            log.info("RAG 同步调用完成 path={} docType={} result={}", path,
                    body.get("docType"), response == null ? null : response.get("status"));
            return response == null ? new LinkedHashMap<>() : response;
        } catch (AgentCallException e) {
            throw e;
        } catch (Exception e) {
            throw new AgentCallException("RAG_SYNC_FAILED", 503, true,
                    "调用 Python RAG 失败：" + e.getClass().getSimpleName());
        }
    }

    @SuppressWarnings("unused")
    private Map<String, Object> cast(Object value) {
        return value instanceof Map ? (Map<String, Object>) value : new LinkedHashMap<>();
    }
}
