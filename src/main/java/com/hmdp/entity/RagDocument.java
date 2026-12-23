package com.hmdp.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.experimental.Accessors;

import java.io.Serializable;
import java.time.LocalDateTime;

/**
 * RAG 文档索引状态（M5-01）。
 *
 * 这张表是“Python 已把哪些源文档写进向量库”的镜像，由 Python 主动回写；
 * Python 不持有数据库凭证，所有状态流转都经 Java 内部接口完成。
 */
@Data
@EqualsAndHashCode(callSuper = false)
@Accessors(chain = true)
@TableName("tb_rag_document")
public class RagDocument implements Serializable {

    private static final long serialVersionUID = 1L;

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    /** shop / blog / comment / faq */
    private String docType;

    /** 源文档 ID；comment 为聚合后的 shopId */
    private Long sourceId;

    private String contentHash;

    /** 源文档更新时间（epoch millis）；用于“版本小于等于已索引版本则跳过” */
    private Long version;

    private Integer chunkCount;

    /** 1 有效 / 0 删除 */
    private Integer status;

    private LocalDateTime updatedAt;
}
