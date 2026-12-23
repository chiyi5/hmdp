package com.hmdp.seckill;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 秒杀结果视图。status 使用前端可识别的枚举名。 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class SeckillResultVO {

    private String requestId;
    private String status;
    private String statusText;
    private Long orderId;
    private String reason;

    public static SeckillResultVO of(String requestId, SeckillRequestStatus status, Long orderId, String reason) {
        return new SeckillResultVO(requestId, status.name(), status.text(), orderId, reason);
    }

    public static SeckillResultVO paid(String requestId, Long orderId) {
        return new SeckillResultVO(requestId, "PAID", "已支付", orderId, null);
    }

    public boolean isTerminal() {
        return "CREATED".equals(status) || "PAID".equals(status)
                || "FAILED".equals(status) || "CANCELLED".equals(status);
    }
}
