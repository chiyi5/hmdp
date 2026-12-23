package com.hmdp.mq.event.payload;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 延迟超时检查事件。 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class OrderTimeoutCheckEvent {

    private Long orderId;
    private String requestId;
    private Long userId;
    private Long voucherId;
}
