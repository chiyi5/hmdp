package com.hmdp.contract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.hmdp.agent.dto.AgentPythonChatRequest;
import com.hmdp.agent.dto.AgentPythonResumeRequest;
import com.hmdp.entity.Shop;
import com.hmdp.entity.Voucher;
import com.hmdp.internal.api.InternalApiResponse;
import com.hmdp.internal.dto.ProfileResponse;
import com.hmdp.internal.dto.ShopSummary;
import com.hmdp.internal.dto.VoucherSummary;
import com.hmdp.mq.event.EventEnvelope;
import com.hmdp.mq.event.EventType;
import com.hmdp.mq.event.payload.ContentChangedEvent;
import com.hmdp.mq.event.payload.OrderTimeoutCheckEvent;
import com.hmdp.mq.event.payload.SeckillOrderRequestedEvent;
import com.hmdp.mq.event.payload.UserBehaviorEvent;
import com.hmdp.mq.support.MqJsonCodec;
import com.hmdp.seckill.SeckillRequestStatus;
import com.hmdp.seckill.SeckillResultVO;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M7-03 契约测试（Java 侧）：
 * 读取仓库共享的 docs/contracts/*.schema.json，校验：
 * 1. Java <-> Python 内部 API DTO 字段与类型一致；
 * 2. RocketMQ EventEnvelope 信封与 4 类核心事件 payload 符合 schema，且版本不兼容明确报错；
 * 3. BFF SSE 事件字段符合 sse-events.schema.json。
 */
class M7ContractSchemaTest {

    private static ObjectMapper mapper;
    private static JsonNode internalApiSchema;
    private static JsonNode mqEnvelopeSchema;
    private static JsonNode sseEventsSchema;

    @BeforeAll
    static void loadSchemas() throws IOException {
        mapper = new ObjectMapper();
        mapper.registerModule(new JavaTimeModule());
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        internalApiSchema = readSchema("internal-api.schema.json");
        mqEnvelopeSchema = readSchema("mq-envelope.schema.json");
        sseEventsSchema = readSchema("sse-events.schema.json");
    }

    private static JsonNode readSchema(String fileName) throws IOException {
        Path path = Paths.get("docs", "contracts", fileName);
        assertTrue(Files.exists(path), "缺少共享契约文件: " + path.toAbsolutePath());
        String content = new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
        return mapper.readTree(content);
    }

    /** 校验 JSON 实例满足 Schema 节点的 required、type、enum、const、minimum、minLength 约束。 */
    private static void assertMatchesSchema(JsonNode schema, JsonNode instance, String context) {
        if (schema.has("type")) {
            JsonNode typeNode = schema.get("type");
            if (typeNode.isTextual()) {
                assertTrue(matchesSingleType(typeNode.asText(), instance),
                        context + " 类型不匹配，期望=" + typeNode.asText() + " 实际=" + instance);
            } else if (typeNode.isArray()) {
                boolean matched = false;
                for (JsonNode t : typeNode) {
                    if (matchesSingleType(t.asText(), instance)) {
                        matched = true;
                        break;
                    }
                }
                assertTrue(matched, context + " 类型不在允许集合中：" + typeNode + " 实际=" + instance);
            }
        }
        if (schema.has("const")) {
            assertEquals(schema.get("const"), instance, context + " const 不一致");
        }
        if (schema.has("enum")) {
            boolean inEnum = false;
            for (JsonNode item : schema.get("enum")) {
                if (item.equals(instance)) {
                    inEnum = true;
                    break;
                }
            }
            assertTrue(inEnum, context + " 值不在枚举中：" + instance + " 允许=" + schema.get("enum"));
        }
        if (schema.has("minLength") && instance.isTextual()) {
            assertTrue(instance.asText().length() >= schema.get("minLength").asInt(),
                    context + " 字符串长度不足：" + instance);
        }
        if (schema.has("minimum") && instance.isNumber()) {
            assertTrue(instance.asDouble() >= schema.get("minimum").asDouble(),
                    context + " 数值小于最小值：" + instance);
        }
        if (schema.has("required") && instance.isObject()) {
            for (JsonNode req : schema.get("required")) {
                String field = req.asText();
                assertTrue(instance.has(field) && !instance.get(field).isNull(),
                        context + " 缺少必填字段：" + field + "，实际=" + instance);
            }
        }
        if (schema.has("properties") && instance.isObject()) {
            JsonNode props = schema.get("properties");
            props.fields().forEachRemaining(entry -> {
                String field = entry.getKey();
                if (instance.has(field)) {
                    assertMatchesSchema(entry.getValue(), instance.get(field), context + "." + field);
                }
            });
        }
        if (schema.has("items") && instance.isArray()) {
            for (int i = 0; i < instance.size(); i++) {
                assertMatchesSchema(schema.get("items"), instance.get(i), context + "[" + i + "]");
            }
        }
    }

    private static boolean matchesSingleType(String type, JsonNode node) {
        switch (type) {
            case "object": return node.isObject();
            case "array": return node.isArray();
            case "string": return node.isTextual();
            case "integer": return node.isIntegralNumber();
            case "number": return node.isNumber();
            case "boolean": return node.isBoolean();
            case "null": return node.isNull();
            default: return true;
        }
    }

    @Test
    void internalApiDtosMatchSharedSchema() throws Exception {
        JsonNode defs = internalApiSchema.get("definitions");

        InternalApiResponse<Map<String, Object>> resp = InternalApiResponse.ok(
                Collections.singletonMap("k", "v"), "tr-contract-01");
        assertMatchesSchema(defs.get("InternalApiResponse"),
                mapper.readTree(mapper.writeValueAsString(resp)), "InternalApiResponse");

        Shop shop = new Shop();
        shop.setId(1L);
        shop.setName("蜀香园");
        shop.setTypeId(1L);
        shop.setArea("大关");
        shop.setAvgPrice(88L);
        shop.setScore(48);
        shop.setSold(500);
        shop.setComments(120);
        ShopSummary shopSummary = ShopSummary.from(shop);
        assertMatchesSchema(defs.get("ShopSummary"),
                mapper.readTree(mapper.writeValueAsString(shopSummary)), "ShopSummary");

        Voucher voucher = new Voucher();
        voucher.setId(10L);
        voucher.setShopId(1L);
        voucher.setTitle("100元代金券");
        voucher.setType(1);
        voucher.setPayValue(8000L);
        voucher.setActualValue(10000L);
        voucher.setStock(50);
        VoucherSummary voucherSummary = VoucherSummary.from(voucher);
        assertMatchesSchema(defs.get("VoucherSummary"),
                mapper.readTree(mapper.writeValueAsString(voucherSummary)), "VoucherSummary");

        ProfileResponse profile = new ProfileResponse(
                1001L,
                Collections.singletonList(new ProfileResponse.Tag("川菜", 0.9)),
                LocalDateTime.now());
        assertMatchesSchema(defs.get("ProfileResponse"),
                mapper.readTree(mapper.writeValueAsString(profile)), "ProfileResponse");

        SeckillResultVO resultVO = SeckillResultVO.of("req-1", SeckillRequestStatus.CREATED, 999L, null);
        assertMatchesSchema(defs.get("SeckillResultVO"),
                mapper.readTree(mapper.writeValueAsString(resultVO)), "SeckillResultVO");

        AgentPythonChatRequest chatReq = new AgentPythonChatRequest();
        chatReq.setUserId(1001L);
        chatReq.setSessionId("s-1");
        chatReq.setMessage("附近火锅");
        chatReq.setTraceId("tr-contract-01");
        chatReq.setDelegationToken("token-1234567890");
        assertMatchesSchema(defs.get("AgentPythonChatRequest"),
                mapper.readTree(mapper.writeValueAsString(chatReq)), "AgentPythonChatRequest");

        AgentPythonResumeRequest resumeReq = new AgentPythonResumeRequest();
        resumeReq.setUserId(1001L);
        resumeReq.setSessionId("s-1");
        resumeReq.setActionId("act-1");
        resumeReq.setApproved(true);
        resumeReq.setTraceId("tr-contract-01");
        resumeReq.setDelegationToken("token-1234567890");
        assertMatchesSchema(defs.get("AgentPythonResumeRequest"),
                mapper.readTree(mapper.writeValueAsString(resumeReq)), "AgentPythonResumeRequest");
    }

    @Test
    void mqEnvelopeAndPayloadsMatchSchemaAndRejectIncompatibleVersion() throws Exception {
        JsonNode defs = mqEnvelopeSchema.get("definitions");
        MqJsonCodec codec = new MqJsonCodec(mapper);

        EventEnvelope<SeckillOrderRequestedEvent> seckillEnv = EventEnvelope.of(
                EventType.SECKILL_ORDER_REQUESTED, "hmdp-order-service", 1001L,
                new SeckillOrderRequestedEvent("req-0001", 1001L, 10L, "127.0.0.1"), "tr-mq-01");
        JsonNode seckillNode = mapper.readTree(codec.toJson(seckillEnv));
        assertMatchesSchema(mqEnvelopeSchema, seckillNode, "SeckillEnvelope");
        assertMatchesSchema(defs.get("SeckillOrderRequestedEvent"), seckillNode.get("payload"), "SeckillPayload");

        EventEnvelope<OrderTimeoutCheckEvent> timeoutEnv = EventEnvelope.of(
                EventType.ORDER_TIMEOUT_CHECK, "hmdp-order-service", 1001L,
                new OrderTimeoutCheckEvent(888L, "req-0001", 1001L, 10L), "tr-mq-02");
        JsonNode timeoutNode = mapper.readTree(codec.toJson(timeoutEnv));
        assertMatchesSchema(mqEnvelopeSchema, timeoutNode, "TimeoutEnvelope");
        assertMatchesSchema(defs.get("OrderTimeoutCheckEvent"), timeoutNode.get("payload"), "TimeoutPayload");

        EventEnvelope<ContentChangedEvent> contentEnv = EventEnvelope.of(
                EventType.CONTENT_CHANGED, "hmdp-content-service", 0L,
                new ContentChangedEvent("shop", 1L, "UPSERT"), "tr-mq-03");
        JsonNode contentNode = mapper.readTree(codec.toJson(contentEnv));
        assertMatchesSchema(mqEnvelopeSchema, contentNode, "ContentEnvelope");
        assertMatchesSchema(defs.get("ContentChangedEvent"), contentNode.get("payload"), "ContentPayload");

        EventEnvelope<UserBehaviorEvent> behaviorEnv = EventEnvelope.of(
                EventType.USER_BEHAVIOR, "hmdp-behavior-service", 1001L,
                new UserBehaviorEvent(UserBehaviorEvent.VIEW, "shop", 1L, Collections.singletonList("川菜")), "tr-mq-04");
        JsonNode behaviorNode = mapper.readTree(codec.toJson(behaviorEnv));
        assertMatchesSchema(mqEnvelopeSchema, behaviorNode, "BehaviorEnvelope");
        assertMatchesSchema(defs.get("UserBehaviorEvent"), behaviorNode.get("payload"), "BehaviorPayload");

        // 版本不兼容必须明确报错（schema const=1 校验）
        seckillEnv.setVersion(99);
        String badVersionJson = codec.toJson(seckillEnv);
        AssertionError schemaErr = assertThrows(AssertionError.class, () ->
                assertMatchesSchema(mqEnvelopeSchema, mapper.readTree(badVersionJson), "BadVersion"));
        assertTrue(schemaErr.getMessage().contains("const"));
    }

    @Test
    void bffSseEventsMatchSharedSchemaAndDetectFieldDrift() throws Exception {
        JsonNode defs = sseEventsSchema.get("definitions");

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("traceId", "tr-sse-01");
        meta.put("sessionId", "s-1");
        meta.put("messageId", "m-1");
        assertMatchesSchema(defs.get("bff_meta"), mapper.valueToTree(meta), "bff_meta");

        Map<String, Object> done = new LinkedHashMap<>();
        done.put("messageId", "m-1");
        done.put("finishReason", "stop");
        Map<String, Object> usage = new LinkedHashMap<>();
        usage.put("input", 100);
        usage.put("output", 40);
        done.put("usage", usage);
        assertMatchesSchema(defs.get("done"), mapper.valueToTree(done), "done");

        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", "AGENT_UNAVAILABLE");
        error.put("message", "服务暂不可用");
        error.put("retryable", true);
        assertMatchesSchema(defs.get("error"), mapper.valueToTree(error), "error");

        // 字段缺失/漂移必须触发契约失败
        Map<String, Object> brokenMeta = new LinkedHashMap<>();
        brokenMeta.put("trace_id", "tr-sse-01");
        brokenMeta.put("sessionId", "s-1");
        assertThrows(AssertionError.class, () ->
                assertMatchesSchema(defs.get("bff_meta"), mapper.valueToTree(brokenMeta), "broken_meta"));
    }
}
