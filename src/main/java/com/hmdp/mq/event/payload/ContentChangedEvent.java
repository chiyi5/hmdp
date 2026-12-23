package com.hmdp.mq.event.payload;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 内容变更事件（M5-11）：触发 RAG 增量索引。 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ContentChangedEvent {

    /** shop / blog / comment / faq */
    private String docType;
    /** 源文档 ID；comment 为聚合后的 shopId */
    private Long sourceId;
    /** UPSERT / DELETE */
    private String op;
}
