package com.hmdp.internal.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 写接口返回。seckill 返回 requestId；claim 返回领取状态。 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class WriteResult {

    private String requestId;
    private String status;
    private String statusText;
    private Long orderId;
    private Long voucherId;

    public static WriteResult seckill(String requestId, String status, String statusText) {
        return new WriteResult(requestId, status, statusText, null, null);
    }

    public static WriteResult claim(Long voucherId, String status, String statusText) {
        return new WriteResult(null, status, statusText, null, voucherId);
    }
}
