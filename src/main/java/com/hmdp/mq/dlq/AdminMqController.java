package com.hmdp.mq.dlq;

import com.hmdp.dto.Result;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.Resource;

/**
 * MQ 管理接口（M1-07），仅对配置了 ADMIN_TOKEN 的管理员开放。
 * 鉴权在 AdminAuthInterceptor，不在方法内重复校验。
 */
@RestController
@RequestMapping("/admin/mq")
public class AdminMqController {

    @Resource
    private DeadLetterService deadLetterService;

    @Resource
    private MqAuditService auditService;

    @GetMapping("/dlq")
    public Result listDlq(@RequestParam String group,
                          @RequestParam(defaultValue = "20") int limit) {
        return Result.ok(deadLetterService.list(group, limit));
    }

    @PostMapping("/dlq/replay")
    public Result replay(@RequestParam String group,
                         @RequestParam String messageId,
                         @RequestHeader(value = "X-Admin-User", required = false, defaultValue = "admin")
                                 String operator) {
        return Result.ok(deadLetterService.replay(group, messageId, operator));
    }

    @GetMapping("/audit")
    public Result audit(@RequestParam String group,
                        @RequestParam(defaultValue = "50") int limit) {
        return Result.ok(auditService.recent(group, limit));
    }
}
