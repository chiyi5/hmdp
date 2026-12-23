package com.hmdp.internal.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

/** 画像读取结果（M3-04）：只返回 Top N 标签，不携带原始对话与 PII。 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ProfileResponse {

    private Long userId;
    private List<Tag> tags;
    private LocalDateTime updatedAt;

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Tag {
        private String tag;
        private Double weight;
        private String category;
        private String source;

        public Tag(String tag, Double weight) {
            this(tag, weight, null, null);
        }
    }

    public static double weight(BigDecimal value) {
        return value == null ? 0D : value.setScale(3, java.math.RoundingMode.HALF_UP).doubleValue();
    }
}
