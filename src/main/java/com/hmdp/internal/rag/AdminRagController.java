package com.hmdp.internal.rag;

import com.hmdp.dto.Result;
import com.hmdp.internal.dto.RagDocStatusBatch;
import com.hmdp.internal.dto.RagDocStatusRequest;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.Resource;
import java.util.Collections;
import java.util.Map;

/**
 * RAG 运维接口（M5-11 / M5-12），仅管理员可用（ADMIN_TOKEN）。
 *
 * 提供手动触发同步与全量重建，便于验收脚本演示“30 秒内可见”与回滚流程。
 */
@RestController
@RequestMapping("/admin/agent/rag")
public class AdminRagController {

    @Resource
    private ContentChangePublisher contentChangePublisher;

    @Resource
    private RagSyncClient ragSyncClient;

    @Resource
    private InternalRagService ragService;

    @Resource
    private RagDocumentStatusService statusService;

    @Resource
    private RagVerificationService verificationService;

    /** 源数据与已索引数量，供验收脚本判断“没数据”还是“链路坏了”。 */
    @GetMapping("/source-counts")
    public Result sourceCounts() {
        return Result.ok(ragService.sourceCounts());
    }

    /** 仅验收用：临时创建一条评论并触发索引，返回 commentId 供脚本清理。 */
    @PostMapping("/verify/comment")
    public Result createVerifyComment(
            @RequestParam(value = "marker", required = false) String marker) {
        return Result.ok(verificationService.createComment(marker));
    }

    @DeleteMapping("/verify/comment/{id}")
    public Result deleteVerifyComment(@PathVariable("id") Long id) {
        return Result.ok(verificationService.deleteComment(id));
    }

    @PostMapping("/sync")
    public Result sync(@RequestParam("docType") String docType,
                       @RequestParam("sourceId") Long sourceId,
                       @RequestParam(value = "op", defaultValue = "UPSERT") String op) {
        contentChangePublisher.publish(docType, sourceId, op);
        return Result.ok(Collections.singletonMap("accepted", true));
    }

    @PostMapping("/rebuild")
    public Result rebuild() {
        return Result.ok(ragSyncClient.rebuild());
    }

    @GetMapping("/documents")
    public Result documents(@RequestParam(value = "docType", required = false) String docType,
                            @RequestParam(value = "limit", defaultValue = "50") int limit) {
        return Result.ok(ragService.status(docType, limit));
    }

    /** 手动回写状态，供验收脚本模拟 Python 上报（不改向量库）。 */
    @PostMapping("/status")
    public Result status(@org.springframework.web.bind.annotation.RequestBody RagDocStatusBatch batch) {
        return Result.ok(statusService.upsert(batch == null ? null : batch.getItems()));
    }

    /** 单条状态，便于 curl 使用。 */
    @PostMapping("/status/one")
    public Result statusOne(@org.springframework.web.bind.annotation.RequestBody RagDocStatusRequest item) {
        return Result.ok(statusService.upsert(Collections.singletonList(item)));
    }

    @SuppressWarnings("unused")
    private Map<String, Object> empty() {
        return Collections.emptyMap();
    }
}
