package com.hmdp.internal.dto;

import lombok.Data;

import java.util.LinkedHashMap;
import java.util.Map;

/** RAG 语料规范化文档（M5-02）。 */
@Data
public class RagDocDto {

    /** shop / blog / comment / faq */
    private String docType;
    private Long sourceId;
    /** 源文档更新时间（epoch millis），同时作为索引版本号 */
    private Long version;
    /** ISO-8601，便于 Python 与日志直接使用 */
    private String updatedAt;
    private boolean deleted;
    /** 规范化正文；切分交给 Python，Java 只负责把业务字段拼成可读文本 */
    private String content;
    private Map<String, Object> meta = new LinkedHashMap<>();
}
