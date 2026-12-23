package com.hmdp.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.experimental.Accessors;

import java.io.Serializable;
import java.math.BigDecimal;
import java.time.LocalDateTime;

/** 用户画像标签（M3-04 读取；M6-02 行为消费写入）。 */
@Data
@EqualsAndHashCode(callSuper = false)
@Accessors(chain = true)
@TableName("tb_user_preference")
public class UserPreference implements Serializable {

    private static final long serialVersionUID = 1L;

    public static final int SOURCE_BEHAVIOR = 0;
    public static final int SOURCE_EXPLICIT = 1;

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    private Long userId;

    private String tag;

    private String category;

    private BigDecimal weight;

    private String source;

    private String evidence;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
