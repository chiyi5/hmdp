package com.hmdp.mq.dlq;

import lombok.AllArgsConstructor;
import lombok.Data;

/** 死信重放结果。 */
@Data
@AllArgsConstructor
public class DeadLetterReplayResult {

    private String messageId;
    private String eventId;
    private String result;
    private String detail;

    public static final String SENT = "SENT";
    public static final String ALREADY_CONSUMED = "ALREADY_CONSUMED";
    public static final String NOT_FOUND = "NOT_FOUND";
    public static final String SEND_FAILED = "SEND_FAILED";
    public static final String INVALID = "INVALID";
}
