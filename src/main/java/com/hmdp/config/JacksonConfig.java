package com.hmdp.config;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.fasterxml.jackson.datatype.jsr310.deser.LocalDateTimeDeserializer;
import com.fasterxml.jackson.datatype.jsr310.ser.LocalDateTimeSerializer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;

import java.io.IOException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * Jackson 全局配置：
 * 1. LocalDateTime 统一格式化为 yyyy-MM-dd HH:mm:ss
 * 2. 反序列化时同时支持 ISO 字符串 和 毫秒时间戳（兼容前端 JS Date.getTime() 的回传）
 */
@Configuration
public class JacksonConfig {

    private static final String DATE_FORMAT = "yyyy-MM-dd HH:mm:ss";
    private static final DateTimeFormatter FORMATTER = DateTimeFormatter.ofPattern(DATE_FORMAT);

    @Bean
    @Primary
    public ObjectMapper objectMapper(Jackson2ObjectMapperBuilder builder) {
        JavaTimeModule javaTimeModule = new JavaTimeModule();

        // 序列化：LocalDateTime → "2022-01-14 11:32:19"
        javaTimeModule.addSerializer(LocalDateTime.class,
                new LocalDateTimeSerializer(FORMATTER));

        // 反序列化：同时支持 ISO 字符串 和 毫秒时间戳
        javaTimeModule.addDeserializer(LocalDateTime.class,
                new LocalDateTimeDeserializer(FORMATTER) {
                    @Override
                    public LocalDateTime deserialize(JsonParser parser, DeserializationContext context) throws IOException {
                        // 如果是数字 → 当作毫秒时间戳处理
                        if (parser.isExpectedStartArrayToken()
                                || parser.currentToken().isNumeric()) {
                            long timestamp = parser.getLongValue();
                            return LocalDateTime.ofInstant(
                                    Instant.ofEpochMilli(timestamp),
                                    ZoneId.systemDefault()
                            );
                        }
                        // 否则走父类逻辑（按字符串格式解析）
                        return super.deserialize(parser, context);
                    }
                });

        return builder
                .modules(javaTimeModule)
                .build()
                .registerModule(javaTimeModule);
    }
}