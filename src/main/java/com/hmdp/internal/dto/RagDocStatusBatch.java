package com.hmdp.internal.dto;

import com.fasterxml.jackson.annotation.JsonFormat;
import lombok.AllArgsConstructor;
import lombok.Data;

import java.util.List;

/** 批量状态回写请求。 */
@Data
@AllArgsConstructor
public class RagDocStatusBatch {

    /** 允许单条写成对象：PowerShell 5.1 的 ConvertTo-Json 会把单元素数组折叠成对象。 */
    @JsonFormat(with = JsonFormat.Feature.ACCEPT_SINGLE_VALUE_AS_ARRAY)
    private List<RagDocStatusRequest> items;

    public RagDocStatusBatch() {
    }
}
