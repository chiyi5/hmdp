package com.hmdp.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 秒杀请求：结果查询与审计的事实来源。
 * 状态码见 SeckillRequestStatus：0 排队 / 1 成功 / 2 失败 / 3 取消 / 4 发送未知。
 */
@Data
@TableName("tb_seckill_request")
public class SeckillRequest {

    @TableId(value = "request_id", type = IdType.INPUT)
    private String requestId;
    private Long userId;
    private Long voucherId;
    private Integer status;
    private Long orderId;
    private String reason;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
