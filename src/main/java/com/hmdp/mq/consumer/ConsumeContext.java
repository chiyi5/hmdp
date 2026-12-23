package com.hmdp.mq.consumer;

import lombok.AllArgsConstructor;
import lombok.Data;

/** 一次消费的上下文，贯穿日志、审计与业务处理。 */
@Data
@AllArgsConstructor
public class ConsumeContext {

    private final String consumerGroup;
    private final String messageId;
    private final String topic;
    private final String tag;
    private final int reconsumeTimes;
    private final String traceId;
    private final long storeTimestamp;
}
