package com.hmdp.internal.dto;

import lombok.AllArgsConstructor;
import lombok.Data;

import java.util.List;

/** 列表统一结构：items 已裁剪，total 是裁剪前的命中总数。 */
@Data
@AllArgsConstructor
public class ListResult<T> {

    private List<T> items;
    private int total;
    private boolean truncated;

    public static <T> ListResult<T> of(List<T> items, int total) {
        return new ListResult<>(items, total, total > items.size());
    }
}
