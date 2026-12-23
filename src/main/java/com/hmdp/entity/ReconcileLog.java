package com.hmdp.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 库存对账日志。 */
@Data
@TableName("tb_reconcile_log")
public class ReconcileLog {

    @TableId(type = IdType.AUTO)
    private Long id;
    private Long voucherId;
    private Integer redisStock;
    private Integer mysqlStock;
    private Integer orderCount;
    private String diffType;
    private String action;
    private LocalDateTime createdAt;
}
