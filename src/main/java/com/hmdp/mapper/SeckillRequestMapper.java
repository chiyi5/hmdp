package com.hmdp.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hmdp.entity.SeckillRequest;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface SeckillRequestMapper extends BaseMapper<SeckillRequest> {

    @Select("SELECT * FROM tb_seckill_request WHERE user_id = #{userId} AND voucher_id = #{voucherId} "
            + "AND status IN (0,1,4) ORDER BY created_at DESC LIMIT 1")
    SeckillRequest findLatestActive(@Param("userId") Long userId, @Param("voucherId") Long voucherId);

    /** 锁住请求行并读取最新状态；必须在事务内调用，锁持有到事务结束。 */
    @Select("SELECT status FROM tb_seckill_request WHERE request_id = #{requestId} FOR UPDATE")
    Integer lockStatus(@Param("requestId") String requestId);

    @Update("UPDATE tb_seckill_request SET status = 1, order_id = #{orderId} "
            + "WHERE request_id = #{requestId} AND status IN (0,4)")
    int markCreated(@Param("requestId") String requestId, @Param("orderId") Long orderId);

    @Update("UPDATE tb_seckill_request SET status = 2, reason = #{reason} "
            + "WHERE request_id = #{requestId} AND status IN (0,4)")
    int markFailed(@Param("requestId") String requestId, @Param("reason") String reason);

    @Update("UPDATE tb_seckill_request SET status = 3, reason = #{reason} "
            + "WHERE request_id = #{requestId} AND status IN (0,1,4)")
    int markCancelled(@Param("requestId") String requestId, @Param("reason") String reason);

    @Update("UPDATE tb_seckill_request SET status = 4 WHERE request_id = #{requestId} AND status = 0")
    int markSendingUnknown(@Param("requestId") String requestId);

    @Select("SELECT * FROM tb_seckill_request WHERE status = #{status} AND updated_at <= #{before} "
            + "ORDER BY updated_at LIMIT #{limit}")
    List<SeckillRequest> findStale(@Param("status") int status,
                                   @Param("before") LocalDateTime before,
                                   @Param("limit") int limit);

    @Select("SELECT COUNT(1) FROM tb_seckill_request WHERE status = #{status}")
    int countByStatus(@Param("status") int status);

    /** 该券的在途请求数（已扣 Redis、未扣 MySQL）；按 status 走 idx_status_created，在途行数很少。 */
    @Select("SELECT COUNT(1) FROM tb_seckill_request WHERE status IN (0,4) AND voucher_id = #{voucherId}")
    int countInFlight(@Param("voucherId") Long voucherId);

    @Select("SELECT DISTINCT user_id FROM tb_seckill_request WHERE status IN (0,4) AND voucher_id = #{voucherId}")
    List<Long> findInFlightUserIds(@Param("voucherId") Long voucherId);

    /** 该券还在排队 / 发送未知，或刚刚变更过的请求数；时间统一用数据库时钟。 */
    @Select("SELECT COUNT(1) FROM tb_seckill_request WHERE voucher_id = #{voucherId} "
            + "AND (status IN (0,4) OR updated_at > NOW(3) - INTERVAL #{quietSeconds} SECOND)")
    int countUnsettled(@Param("voucherId") Long voucherId, @Param("quietSeconds") long quietSeconds);
}
