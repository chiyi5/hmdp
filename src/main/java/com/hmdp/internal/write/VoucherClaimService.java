package com.hmdp.internal.write;

import com.hmdp.entity.UserVoucher;
import com.hmdp.entity.Voucher;
import com.hmdp.internal.api.InternalApiException;
import com.hmdp.internal.api.InternalErrorCode;
import com.hmdp.internal.dto.WriteResult;
import com.hmdp.mapper.UserVoucherMapper;
import com.hmdp.profile.UserBehaviorPublisher;
import com.hmdp.seckill.AfterCommit;
import com.hmdp.service.IVoucherService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.Resource;
import java.time.LocalDateTime;

/**
 * 普通券领取（M3-05/M3-06）。
 *
 * 语义：tb_voucher.type=0 为普通券，type=1 为秒杀券（必须走秒杀链路）。
 * 本演示的 tb_voucher 没有库存列，因此领取只记录一次有效领取，
 * 库存/核销留给 M6-05 的券工具与后续支付范围。
 */
@Slf4j
@Service
public class VoucherClaimService {

    @Resource
    private IVoucherService voucherService;

    @Resource
    private UserVoucherMapper userVoucherMapper;

    @Resource
    private UserBehaviorPublisher userBehaviorPublisher;

    @Transactional
    public WriteResult claim(Long userId, Long voucherId) {
        if (userId == null || voucherId == null) {
            throw new InternalApiException(InternalErrorCode.INVALID_ARGUMENT, "userId/voucherId 不能为空");
        }
        Voucher voucher = voucherService.getById(voucherId);
        if (voucher == null || voucher.getStatus() == null || voucher.getStatus() != 1) {
            throw new InternalApiException(InternalErrorCode.VOUCHER_NOT_FOUND, "优惠券不存在或已失效");
        }
        if (voucher.getType() != null && voucher.getType() == 1) {
            throw new InternalApiException(InternalErrorCode.VOUCHER_IS_SECKILL,
                    "这是秒杀券，请通过秒杀接口参与");
        }

        UserVoucher record = new UserVoucher()
                .setUserId(userId)
                .setVoucherId(voucherId)
                .setStatus(UserVoucher.STATUS_CLAIMED)
                .setClaimedAt(LocalDateTime.now());
        try {
            userVoucherMapper.insert(record);
        } catch (DuplicateKeyException e) {
            // 唯一键 user_id + voucher_id 是最终防线；并发下也只会有一条
            log.info("重复领取 userId={} voucherId={}", userId, voucherId);
            throw new InternalApiException(InternalErrorCode.VOUCHER_ALREADY_CLAIMED, "该券已领取");
        }
        if (userBehaviorPublisher != null) {
            AfterCommit.run(() -> userBehaviorPublisher.voucherClaimed(userId, voucher));
        }
        return WriteResult.claim(voucherId, "CLAIMED", "领取成功");
    }
}
