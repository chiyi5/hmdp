package com.hmdp.mq.event.payload;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 用户行为事件载荷（M6-01，设计文档 3.5 / 5.3）。
 *
 * behavior: VIEW / LIKE / FAVORITE / CLAIM / ORDER
 * targetType: shop / blog / voucher / order
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class UserBehaviorEvent {

    public static final String VIEW = "VIEW";
    public static final String LIKE = "LIKE";
    public static final String FAVORITE = "FAVORITE";
    public static final String CLAIM = "CLAIM";
    public static final String ORDER = "ORDER";

    private String behavior;
    private String targetType;
    private Long targetId;
    private List<String> tags;
    private Long shopId;
    private Long typeId;

    public UserBehaviorEvent(String behavior, String targetType, Long targetId, List<String> tags) {
        this(behavior, targetType, targetId, tags, null, null);
    }
}
