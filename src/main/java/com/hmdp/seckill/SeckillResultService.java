package com.hmdp.seckill;

import com.hmdp.entity.SeckillRequest;
import com.hmdp.entity.VoucherOrder;
import com.hmdp.mapper.VoucherOrderMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.util.Map;

/**
 * 结果查询（M2-11）：Redis → tb_seckill_request → tb_voucher_order。
 * Redis 丢失时仍能返回正确状态，并回填缓存。
 */
@Slf4j
@Service
public class SeckillResultService {

    private static final String F_STATUS = "status";
    private static final String F_ORDER_ID = "orderId";
    private static final String F_REASON = "reason";
    private static final String F_USER_ID = "userId";

    @Resource
    private SeckillCacheService cacheService;

    @Resource
    private SeckillRequestService requestService;

    @Resource
    private VoucherOrderMapper voucherOrderMapper;

    public SeckillResultVO query(String requestId, Long currentUserId) {
        Map<String, String> cache = cacheService.getRequest(requestId);
        if (!cache.isEmpty()) {
            Long owner = parseLong(cache.get(F_USER_ID));
            if (owner != null && !owner.equals(currentUserId)) {
                throw new SeckillAccessDeniedException();
            }
            String cachedStatus = cache.get(F_STATUS);
            if (cachedStatus == null) {
                log.warn("结果缓存缺少 status requestId={} cache={}", requestId, cache);
            }
            SeckillRequestStatus status = SeckillRequestStatus.fromName(cachedStatus);
            SeckillResultVO vo = SeckillResultVO.of(requestId, status, parseLong(cache.get(F_ORDER_ID)),
                    cache.get(F_REASON));
            SeckillResultVO enriched = enrichWithOrder(vo);
            log.debug("结果查询（缓存） requestId={} cachedStatus={} returned={}",
                    requestId, cachedStatus, enriched.getStatus());
            return enriched;
        }

        SeckillRequest request = requestService.get(requestId);
        if (request != null) {
            if (!request.getUserId().equals(currentUserId)) {
                throw new SeckillAccessDeniedException();
            }
            cacheService.backfill(request);
            SeckillResultVO vo = SeckillResultVO.of(requestId,
                    SeckillRequestStatus.fromDb(request.getStatus()), request.getOrderId(), request.getReason());
            SeckillResultVO enriched = enrichWithOrder(vo);
            log.debug("结果查询（DB） requestId={} dbStatus={} returned={}",
                    requestId, request.getStatus(), enriched.getStatus());
            return enriched;
        }

        VoucherOrder order = voucherOrderMapper.findByRequestId(requestId);
        if (order != null) {
            if (!order.getUserId().equals(currentUserId)) {
                throw new SeckillAccessDeniedException();
            }
            SeckillRequestStatus status = order.getStatus() != null && order.getStatus() == 4
                    ? SeckillRequestStatus.CANCELLED : SeckillRequestStatus.CREATED;
            log.debug("结果查询（订单回源） requestId={} orderId={} orderStatus={}",
                    requestId, order.getId(), order.getStatus());
            return enrichWithOrder(SeckillResultVO.of(requestId, status, order.getId(), null));
        }
        log.debug("结果查询不存在 requestId={} user={}", requestId, currentUserId);
        return null;
    }

    private SeckillResultVO enrichWithOrder(SeckillResultVO vo) {
        if (vo.getOrderId() == null) {
            return vo;
        }
        VoucherOrder order = voucherOrderMapper.selectById(vo.getOrderId());
        if (order == null) {
            return vo;
        }
        if (order.getStatus() != null && (order.getStatus() == 2 || order.getStatus() == 3)) {
            return SeckillResultVO.paid(vo.getRequestId(), vo.getOrderId());
        }
        if (order.getStatus() != null && order.getStatus() == 4) {
            return SeckillResultVO.of(vo.getRequestId(), SeckillRequestStatus.CANCELLED,
                    vo.getOrderId(), "超时未支付");
        }
        return vo;
    }

    private Long parseLong(String value) {
        try {
            return value == null ? null : Long.valueOf(value);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
