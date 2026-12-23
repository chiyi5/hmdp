package com.hmdp.controller;

import com.hmdp.dto.Result;
import com.hmdp.seckill.SeckillSubmitResult;
import com.hmdp.service.IVoucherOrderService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.Resource;
import javax.servlet.http.HttpServletRequest;
import java.util.HashMap;
import java.util.Map;

/**
 * 秒杀接单接口。
 * 202：已受理（排队/发送未知）；503：系统繁忙；429：限流；其余业务校验 200 + success=false。
 */
@RestController
@RequestMapping("/voucher-order")
public class VoucherOrderController {

    @Resource
    private IVoucherOrderService voucherOrderService;

    @PostMapping("seckill/{id}")
    public ResponseEntity<Result> seckillVoucher(@PathVariable("id") Long voucherId,
                                                 HttpServletRequest request) {
        String ip = getClientIp(request);
        SeckillSubmitResult result = voucherOrderService.seckillVoucher(voucherId, ip);

        if (result.isAccepted()) {
            Map<String, Object> data = new HashMap<>();
            data.put("requestId", result.getRequestId());
            data.put("status", result.getStatus());
            data.put("statusText", result.getStatusText());
            return ResponseEntity.status(202).body(Result.ok(data));
        }
        if (result.getHttpStatus() == 200) {
            return ResponseEntity.ok(Result.fail(result.getMessage()));
        }
        return ResponseEntity.status(result.getHttpStatus()).body(Result.fail(result.getMessage()));
    }

    private String getClientIp(HttpServletRequest request) {
        String ip = request.getHeader("X-Forwarded-For");
        if (ip == null || ip.isEmpty() || "unknown".equalsIgnoreCase(ip)) {
            ip = request.getHeader("X-Real-IP");
        }
        if (ip == null || ip.isEmpty() || "unknown".equalsIgnoreCase(ip)) {
            ip = request.getRemoteAddr();
        }
        if (ip != null && ip.contains(",")) {
            ip = ip.split(",")[0].trim();
        }
        return ip;
    }
}
