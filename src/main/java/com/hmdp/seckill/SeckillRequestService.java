package com.hmdp.seckill;

import com.hmdp.entity.SeckillRequest;
import com.hmdp.mapper.SeckillRequestMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.util.List;

/** 秒杀请求事实表读写；所有状态变更都用 SQL 的 WHERE status 做 CAS。 */
@Service
public class SeckillRequestService {

    @Resource
    private SeckillRequestMapper mapper;

    @Transactional
    public SeckillRequest createQueued(String requestId, Long userId, Long voucherId) {
        SeckillRequest request = new SeckillRequest();
        request.setRequestId(requestId);
        request.setUserId(userId);
        request.setVoucherId(voucherId);
        request.setStatus(SeckillRequestStatus.QUEUED.dbCode());
        request.setCreatedAt(LocalDateTime.now());
        request.setUpdatedAt(LocalDateTime.now());
        mapper.insert(request);
        return request;
    }

    public SeckillRequest get(String requestId) {
        return requestId == null ? null : mapper.selectById(requestId);
    }

    public SeckillRequest findLatestActive(Long userId, Long voucherId) {
        return mapper.findLatestActive(userId, voucherId);
    }

    /**
     * 锁住请求行并判断它是否已被收尾（FAILED / CANCELLED）。
     *
     * 必须在事务内调用：锁持有到事务提交，期间核查任务的 markFailed 会等待，
     * 因此“落单”和“判失败并回补”只会有一个生效。
     */
    public boolean lockAndCheckClosed(String requestId) {
        Integer status = mapper.lockStatus(requestId);
        return status != null
                && (status == SeckillRequestStatus.FAILED.dbCode()
                || status == SeckillRequestStatus.CANCELLED.dbCode());
    }

    public boolean markCreated(String requestId, Long orderId) {
        return requestId != null && mapper.markCreated(requestId, orderId) == 1;
    }

    public boolean markFailed(String requestId, String reason) {
        return requestId != null && mapper.markFailed(requestId, reason) == 1;
    }

    public boolean markCancelled(String requestId, String reason) {
        return requestId != null && mapper.markCancelled(requestId, reason) == 1;
    }

    public boolean markSendingUnknown(String requestId) {
        return requestId != null && mapper.markSendingUnknown(requestId) == 1;
    }

    public List<SeckillRequest> findStale(SeckillRequestStatus status, LocalDateTime before, int limit) {
        return mapper.findStale(status.dbCode(), before, limit);
    }

    /** 该券的在途请求数：已扣 Redis、还没扣 MySQL。 */
    public int countInFlight(Long voucherId) {
        return mapper.countInFlight(voucherId);
    }

    /** 该券在途请求对应的用户集合，用于 Redis 重建去重 Set。 */
    public List<Long> findInFlightUserIds(Long voucherId) {
        List<Long> ids = mapper.findInFlightUserIds(voucherId);
        return ids == null ? java.util.Collections.emptyList() : ids;
    }

    /**
     * 该券是否还有未落定的请求。
     *
     * 在途请求已扣 Redis、未扣 MySQL；刚变更的请求可能已改 MySQL、还没回补 Redis。
     * 这两种情况下库存差值都是暂时的，不能当成异常修复。
     */
    public boolean hasUnsettled(Long voucherId, long quietSeconds) {
        return mapper.countUnsettled(voucherId, quietSeconds) > 0;
    }

    public int countByStatus(SeckillRequestStatus status) {
        return mapper.countByStatus(status.dbCode());
    }
}
