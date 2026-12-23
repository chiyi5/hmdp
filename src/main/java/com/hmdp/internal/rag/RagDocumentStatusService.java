package com.hmdp.internal.rag;

import com.hmdp.entity.RagDocument;
import com.hmdp.internal.api.InternalApiException;
import com.hmdp.internal.api.InternalErrorCode;
import com.hmdp.internal.dto.RagDocStatusRequest;
import com.hmdp.mapper.RagDocumentMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.Resource;
import java.util.List;

/**
 * 索引状态回写（M5-07）。
 *
 * Python 索引完成后回报 contentHash/version/chunkCount/status；
 * 同一 doc_type+source_id 只保留一行，重复回写是幂等的。
 */
@Slf4j
@Service
public class RagDocumentStatusService {

    @Resource
    private RagDocumentMapper ragDocumentMapper;

    @Transactional
    public int upsert(List<RagDocStatusRequest> items) {
        if (items == null || items.isEmpty()) {
            return 0;
        }
        int changed = 0;
        for (RagDocStatusRequest item : items) {
            validate(item);
            RagDocument existing = ragDocumentMapper.selectByTypeSource(item.getDocType(), item.getSourceId());
            if (existing == null) {
                RagDocument doc = new RagDocument()
                        .setDocType(item.getDocType())
                        .setSourceId(item.getSourceId())
                        .setContentHash(item.getContentHash())
                        .setVersion(item.getVersion())
                        .setChunkCount(item.getChunkCount())
                        .setStatus(item.getStatus());
                ragDocumentMapper.insert(doc);
            } else {
                // 不要用 updateById(entity)：它会把旧的 updated_at 一起写进 SET，
                // 覆盖 MySQL 的 ON UPDATE CURRENT_TIMESTAMP，导致“状态回写时间”永远不变。
                ragDocumentMapper.update(null, new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<RagDocument>()
                        .eq("id", existing.getId())
                        .set("content_hash", item.getContentHash())
                        .set("version", item.getVersion())
                        .set("chunk_count", item.getChunkCount())
                        .set("status", item.getStatus()));
            }
            changed++;
        }
        log.info("RAG 索引状态回写 count={}", changed);
        return changed;
    }

    private void validate(RagDocStatusRequest item) {
        if (item == null) {
            throw new InternalApiException(InternalErrorCode.INVALID_ARGUMENT, "状态项不能为空");
        }
        if (!InternalRagService.DOC_TYPES.contains(item.getDocType())) {
            throw new InternalApiException(InternalErrorCode.INVALID_ARGUMENT,
                    "docType 只支持 " + String.join("/", InternalRagService.DOC_TYPES));
        }
        if (item.getSourceId() == null || item.getSourceId() <= 0) {
            throw new InternalApiException(InternalErrorCode.INVALID_ARGUMENT, "sourceId 必须为正整数");
        }
        if (item.getContentHash() == null || item.getContentHash().length() != 64) {
            throw new InternalApiException(InternalErrorCode.INVALID_ARGUMENT,
                    "contentHash 必须是 64 位 SHA-256 十六进制");
        }
        if (item.getVersion() == null || item.getVersion() < 0) {
            throw new InternalApiException(InternalErrorCode.INVALID_ARGUMENT, "version 不能为空");
        }
        if (item.getChunkCount() == null || item.getChunkCount() < 0 || item.getChunkCount() > 1000) {
            throw new InternalApiException(InternalErrorCode.INVALID_ARGUMENT,
                    "chunkCount 必须在 0-1000 之间");
        }
        if (item.getStatus() == null || (item.getStatus() != 0 && item.getStatus() != 1)) {
            throw new InternalApiException(InternalErrorCode.INVALID_ARGUMENT, "status 只能是 0 或 1");
        }
    }
}
