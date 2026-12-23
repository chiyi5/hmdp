package com.hmdp.seckill;

import com.hmdp.entity.VoucherOrder;
import com.hmdp.mapper.SeckillVoucherMapper;
import com.hmdp.mapper.VoucherOrderMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.Resource;

/**
 * 订单取消（超时消息与兜底扫描共用）。
 * CAS 更新 status=4 是唯一的“取消闸门”，重复触发不会重复回补。
 */
@Slf4j
@Service
public class SeckillCancelService {

    @Resource
    private VoucherOrderMapper voucherOrderMapper;

    @Resource
    private SeckillVoucherMapper seckillVoucherMapper;

    @Resource
    private SeckillRequestService requestService;

    @Resource
    private SeckillCacheService cacheService;

    @Resource
    private SeckillMetrics metrics;

    @Transactional
    public boolean cancelOrder(Long orderId, String reason) {
        VoucherOrder order = voucherOrderMapper.selectById(orderId);
        if (order == null || order.getStatus() == null || order.getStatus() != 1) {
            return false;
        }
        if (voucherOrderMapper.cancelIfUnpaid(orderId) == 0) {
            return false;
        }
        seckillVoucherMapper.addStock(order.getVoucherId());
        if (order.getRequestId() != null) {
            requestService.markCancelled(order.getRequestId(), reason);
        }
        metrics.recordCancel("CANCELLED");

        final Long voucherId = order.getVoucherId();
        final Long userId = order.getUserId();
        final String requestId = order.getRequestId();
        AfterCommit.run(() -> {
            cacheService.compensateOnce("order:" + orderId, voucherId, userId);
            if (requestId != null) {
                cacheService.markCancelled(requestId, reason);
                cacheService.unbindRequest(userId, voucherId);
            }
        });
        log.info("取消未支付订单 orderId={} voucherId={} userId={} reason={}",
                orderId, voucherId, userId, reason);
        return true;
    }
}
