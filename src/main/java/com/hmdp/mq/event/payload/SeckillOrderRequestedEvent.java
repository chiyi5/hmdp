package com.hmdp.mq.event.payload;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 秒杀订单受理事件：只带定位信息，不带订单实体。 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class SeckillOrderRequestedEvent {

    private String requestId;
    private Long userId;
    private Long voucherId;
    private String clientIp;
}
