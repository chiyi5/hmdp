package com.hmdp.internal.dto;

import lombok.Data;

/** Python 索引完成后的状态回写（M5-07）。status=0 表示源文档已删除。 */
@Data
public class RagDocStatusRequest {

    private String docType;
    private Long sourceId;
    private String contentHash;
    private Long version;
    private Integer chunkCount;
    private Integer status;
}
