package com.hmdp.internal.audit;

import com.hmdp.dto.Result;
import com.hmdp.mapper.AgentToolAuditMapper;
import com.hmdp.mapper.AgentWriteAuditMapper;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.Resource;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 按 traceId / actionId 查工具与写操作审计（M3-07 / M6-09）。
 * 走现有 /admin/** 的 AdminAuthInterceptor，仅本地管理端可用。
 */
@RestController
@RequestMapping("/admin/agent-audit")
public class AdminAgentAuditController {

    @Resource
    private AgentToolAuditMapper auditMapper;

    @Resource
    private AgentWriteAuditMapper writeAuditMapper;

    @GetMapping
    public Result byTrace(@RequestParam("traceId") String traceId,
                          @RequestParam(value = "limit", defaultValue = "50") int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        return Result.ok(auditMapper.findByTraceId(traceId, safeLimit));
    }

    @GetMapping("/writes")
    public Result writes(@RequestParam(value = "traceId", required = false) String traceId,
                         @RequestParam(value = "actionId", required = false) String actionId,
                         @RequestParam(value = "limit", defaultValue = "50") int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        if (actionId != null && !actionId.trim().isEmpty()) {
            return Result.ok(writeAuditMapper.findByActionId(actionId.trim(), safeLimit));
        }
        if (traceId != null && !traceId.trim().isEmpty()) {
            return Result.ok(writeAuditMapper.findByTraceId(traceId.trim(), safeLimit));
        }
        return Result.fail("traceId 或 actionId 至少提供一个");
    }

    @GetMapping("/trace/{traceId}")
    public Result fullTrace(@PathVariable("traceId") String traceId,
                            @RequestParam(value = "limit", defaultValue = "50") int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("traceId", traceId);
        data.put("toolAudits", auditMapper.findByTraceId(traceId, safeLimit));
        data.put("writeAudits", writeAuditMapper.findByTraceId(traceId, safeLimit));
        return Result.ok(data);
    }
}
