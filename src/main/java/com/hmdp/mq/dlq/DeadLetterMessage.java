package com.hmdp.mq.dlq;

import lombok.AllArgsConstructor;
import lombok.Data;

/** 死信消息视图。 */
@Data
@AllArgsConstructor
public class DeadLetterMessage {

    private String messageId;
    private String originTopic;
    private String tag;
    private String keys;
    private String eventId;
    private String eventType;
    private String body;
    private long storeTimestamp;
    private int reconsumeTimes;
}
