package com.hmdp.internal.dto;

import lombok.AllArgsConstructor;
import lombok.Data;

import java.util.List;

/** RAG 批量取数分页结果（M5-02）。 */
@Data
@AllArgsConstructor
public class RagDocPage {

    private List<RagDocDto> items;
    private int page;
    private int size;
    private long total;
    private boolean hasMore;

    public static RagDocPage of(List<RagDocDto> items, int page, int size, long total) {
        long consumed = (long) (page - 1) * size + items.size();
        return new RagDocPage(items, page, size, total, consumed < total);
    }
}
