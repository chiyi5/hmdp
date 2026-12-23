package com.hmdp.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hmdp.entity.VoucherOrder;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface VoucherOrderMapper extends BaseMapper<VoucherOrder> {

    @Select("SELECT * FROM tb_voucher_order WHERE user_id = #{userId} AND voucher_id = #{voucherId} "
            + "AND status IN (1,2,3) LIMIT 1")
    VoucherOrder findActive(@Param("userId") Long userId, @Param("voucherId") Long voucherId);

    @Select("SELECT * FROM tb_voucher_order WHERE request_id = #{requestId} LIMIT 1")
    VoucherOrder findByRequestId(@Param("requestId") String requestId);

    @Update("UPDATE tb_voucher_order SET status = 4, update_time = NOW(3) "
            + "WHERE id = #{orderId} AND status = 1")
    int cancelIfUnpaid(@Param("orderId") Long orderId);

    @Select("SELECT * FROM tb_voucher_order WHERE status = 1 AND create_time < #{cutoff} "
            + "ORDER BY create_time LIMIT #{limit}")
    List<VoucherOrder> findTimeoutOrders(@Param("cutoff") LocalDateTime cutoff, @Param("limit") int limit);

    @Select("SELECT COUNT(1) FROM tb_voucher_order WHERE voucher_id = #{voucherId} AND status IN (1,2,3)")
    int countActiveByVoucher(@Param("voucherId") Long voucherId);

    @Select("SELECT DISTINCT user_id FROM tb_voucher_order WHERE voucher_id = #{voucherId} AND status IN (1,2,3)")
    List<Long> findActiveUserIdsByVoucher(@Param("voucherId") Long voucherId);
}
