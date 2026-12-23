package com.hmdp.internal.api;

import com.hmdp.internal.auth.DelegationTokenService;
import com.hmdp.internal.auth.RequireScope;
import com.hmdp.internal.dto.RagDocPage;
import com.hmdp.internal.dto.RagDocStatusBatch;
import com.hmdp.internal.rag.InternalRagService;
import com.hmdp.internal.rag.RagDocumentStatusService;
import com.hmdp.mq.support.TraceContext;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.Resource;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * RAG 内部接口（M5-02 / M5-07）。
 *
 * - GET /docs 供 Python 全量与增量拉取；scope=tools:read。
 * - POST /docs/status 供 Python 回写索引状态；scope=rag:sync。
 * - GET /status 供管理端与验收脚本排障；scope=rag:sync。
 */
@RestController
@RequestMapping("/internal/agent/rag")
public class InternalRagController {

    @Resource
    private InternalRagService ragService;

    @Resource
    private RagDocumentStatusService statusService;

    @GetMapping("/docs")
    @RequireScope(DelegationTokenService.SCOPE_READ)
    public ResponseEntity<InternalApiResponse<RagDocPage>> docs(
            @RequestParam("docType") String docType,
            @RequestParam(value = "updatedAfter", required = false) String updatedAfter,
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "size", defaultValue = "100") int size) {
        RagDocPage result = ragService.docs(docType, updatedAfter, page, size);
        return ResponseEntity.ok(InternalApiResponse.ok(result, TraceContext.currentTraceId()));
    }

    @GetMapping("/docs/{docType}/{sourceId}")
    @RequireScope(DelegationTokenService.SCOPE_READ)
    public ResponseEntity<InternalApiResponse<com.hmdp.internal.dto.RagDocDto>> doc(
            @org.springframework.web.bind.annotation.PathVariable("docType") String docType,
            @org.springframework.web.bind.annotation.PathVariable("sourceId") Long sourceId) {
        com.hmdp.internal.dto.RagDocDto result = ragService.doc(docType, sourceId);
        if (result == null) {
            throw new com.hmdp.internal.api.InternalApiException(
                    com.hmdp.internal.api.InternalErrorCode.NOT_FOUND, "源文档不存在或已删除");
        }
        return ResponseEntity.ok(InternalApiResponse.ok(result, TraceContext.currentTraceId()));
    }

    @PostMapping("/docs/status")
    @RequireScope(DelegationTokenService.SCOPE_RAG)
    public ResponseEntity<InternalApiResponse<Map<String, Object>>> status(
            @RequestBody RagDocStatusBatch batch) {
        int changed = statusService.upsert(batch == null ? null : batch.getItems());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("changed", changed);
        return ResponseEntity.ok(InternalApiResponse.ok(data, TraceContext.currentTraceId()));
    }

    @GetMapping("/status")
    @RequireScope(DelegationTokenService.SCOPE_RAG)
    public ResponseEntity<InternalApiResponse<Map<String, Object>>> statusList(
            @RequestParam(value = "docType", required = false) String docType,
            @RequestParam(value = "limit", defaultValue = "50") int limit) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("items", ragService.status(docType, limit));
        return ResponseEntity.ok(InternalApiResponse.ok(data, TraceContext.currentTraceId()));
    }
}
