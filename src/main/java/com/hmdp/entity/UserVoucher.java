package com.hmdp.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.experimental.Accessors;

import java.io.Serializable;
import java.time.LocalDateTime;

/**
 * 普通优惠券领取记录（M3-05）。
 *
 * 唯一键 user_id + voucher_id：同一用户同一券只有一条记录；重复领取返回
 * VOUCHER_ALREADY_CLAIMED，而不是新增行或 500。
 */
@Data
@EqualsAndHashCode(callSuper = false)
@Accessors(chain = true)
@TableName("tb_user_voucher")
public class UserVoucher implements Serializable {

    private static final long serialVersionUID = 1L;

    public static final int STATUS_CLAIMED = 1;
    public static final int STATUS_USED = 2;
    public static final int STATUS_EXPIRED = 3;

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    private Long userId;

    private Long voucherId;

    private Integer status;

    private LocalDateTime claimedAt;

    private LocalDateTime usedAt;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
