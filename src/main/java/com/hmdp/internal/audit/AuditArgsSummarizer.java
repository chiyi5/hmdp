package com.hmdp.internal.audit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.util.ContentCachingRequestWrapper;

import javax.annotation.Resource;
import javax.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

/**
 * 审计参数摘要（M3-07）。
 *
 * 只保留“查得懂、但不泄密”的信息：路径、查询参数、请求体字段；
 * token/password/phone/idempotency 等敏感键统一脱敏；总长度截断到 512。
 */
@Slf4j
@Component
public class AuditArgsSummarizer {

    /** 与 tb_agent_tool_audit.args_summary VARCHAR(512) 一致，省略号也算在内，超出会导致整条审计写入失败 */
    private static final int MAX_LENGTH = 512;
    private static final String ELLIPSIS = "...";
    private static final Set<String> SENSITIVE = new java.util.HashSet<>(java.util.Arrays.asList(
            "token", "authorization", "password", "passwd", "phone", "mobile", "idcard",
            "idnumber", "secret", "apikey", "api_key", "idempotency-key"));

    @Resource
    private ObjectMapper objectMapper;

    public String summarize(HttpServletRequest request) {
        StringBuilder builder = new StringBuilder();
        builder.append(request.getMethod()).append(' ').append(request.getRequestURI());
        if (request.getQueryString() != null && !request.getQueryString().isEmpty()) {
            builder.append('?').append(maskQuery(request.getQueryString()));
        }
        String body = readBody(request);
        if (!body.isEmpty()) {
            builder.append(" body=").append(maskJson(body));
        }
        String text = builder.toString().replaceAll("[\\r\\n\\t]+", " ");
        return text.length() > MAX_LENGTH
                ? text.substring(0, MAX_LENGTH - ELLIPSIS.length()) + ELLIPSIS : text;
    }

    private String readBody(HttpServletRequest request) {
        if (!(request instanceof ContentCachingRequestWrapper)) {
            return "";
        }
        byte[] content = ((ContentCachingRequestWrapper) request).getContentAsByteArray();
        if (content == null || content.length == 0) {
            return "";
        }
        return new String(content, StandardCharsets.UTF_8);
    }

    private String maskQuery(String query) {
        StringBuilder result = new StringBuilder();
        for (String pair : query.split("&")) {
            if (result.length() > 0) {
                result.append('&');
            }
            int index = pair.indexOf('=');
            String key = index < 0 ? pair : pair.substring(0, index);
            if (isSensitive(key) && index >= 0) {
                result.append(key).append("=***");
            } else {
                result.append(pair);
            }
        }
        return result.toString();
    }

    private String maskJson(String json) {
        try {
            JsonNode node = objectMapper.readTree(json);
            maskNode(node);
            return objectMapper.writeValueAsString(node);
        } catch (Exception e) {
            // 非 JSON 请求体：整体脱敏，避免把未知格式的敏感信息写进审计
            return "***";
        }
    }

    private void maskNode(JsonNode node) {
        if (node instanceof ObjectNode) {
            ObjectNode object = (ObjectNode) node;
            Iterator<Map.Entry<String, JsonNode>> fields = object.fields();
            java.util.List<String> toMask = new java.util.ArrayList<>();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                if (isSensitive(field.getKey())) {
                    toMask.add(field.getKey());
                } else {
                    maskNode(field.getValue());
                }
            }
            for (String key : toMask) {
                object.put(key, "***");
            }
        } else if (node instanceof ArrayNode) {
            for (JsonNode child : node) {
                maskNode(child);
            }
        }
    }

    private boolean isSensitive(String key) {
        if (key == null) {
            return false;
        }
        String lower = key.toLowerCase().replace("_", "").replace("-", "");
        for (String sensitive : SENSITIVE) {
            if (lower.contains(sensitive.replace("_", "").replace("-", ""))) {
                return true;
            }
        }
        return false;
    }
}
