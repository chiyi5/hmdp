package com.hmdp.mq.support;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmdp.mq.event.EventEnvelope;
import org.springframework.stereotype.Component;

import java.io.IOException;

/**
 * MQ 专用 JSON 编解码。
 *
 * 与 Web 的 ObjectMapper 隔离，显式关闭“未知字段报错”，
 * 保证生产方新增字段时老消费者仍能消费（设计文档 3.1）。
 */
@Component
public class MqJsonCodec {

    private final ObjectMapper mapper;

    public MqJsonCodec(ObjectMapper objectMapper) {
        this.mapper = objectMapper.copy();
        this.mapper.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    }

    public String toJson(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (IOException e) {
            throw new MqSerializationException("消息序列化失败", e);
        }
    }

    public <T> EventEnvelope<T> parseEnvelope(String json, Class<T> payloadType) {
        JavaType type = mapper.getTypeFactory().constructParametricType(EventEnvelope.class, payloadType);
        try {
            return mapper.readValue(json, type);
        } catch (IOException e) {
            throw new MqSerializationException("消息反序列化失败", e);
        }
    }

    public <T> T convert(Object value, Class<T> type) {
        return mapper.convertValue(value, type);
    }
}
