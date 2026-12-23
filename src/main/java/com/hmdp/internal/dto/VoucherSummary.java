package com.hmdp.internal.dto;

import com.hmdp.entity.Voucher;
import lombok.Data;

import java.time.LocalDateTime;

/** 券摘要（M3-04）。stock/begin/end 只对秒杀券有值。 */
@Data
public class VoucherSummary {

    private Long voucherId;
    private Long shopId;
    private String title;
    private String subTitle;
    private Long payValue;
    private Long actualValue;
    private Integer type;
    private Integer status;
    private String rules;
    private Integer stock;
    private LocalDateTime beginTime;
    private LocalDateTime endTime;

    public static VoucherSummary from(Voucher voucher) {
        if (voucher == null) {
            return null;
        }
        VoucherSummary summary = new VoucherSummary();
        summary.setVoucherId(voucher.getId());
        summary.setShopId(voucher.getShopId());
        summary.setTitle(voucher.getTitle());
        summary.setSubTitle(voucher.getSubTitle());
        summary.setPayValue(voucher.getPayValue());
        summary.setActualValue(voucher.getActualValue());
        summary.setType(voucher.getType());
        summary.setStatus(voucher.getStatus());
        summary.setRules(voucher.getRules());
        summary.setStock(voucher.getStock());
        summary.setBeginTime(voucher.getBeginTime());
        summary.setEndTime(voucher.getEndTime());
        return summary;
    }
}
