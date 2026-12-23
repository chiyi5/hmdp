package com.hmdp.profile;

import com.hmdp.dto.Result;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 管理端画像运维接口（走 /admin/** 的 AdminAuthInterceptor）：
 * 手动触发衰减（默认当前时间，测试可传模拟偏移天数）。
 */
@RestController
@RequestMapping("/admin/agent/profile")
public class AdminProfileController {

    @Resource
    private UserPreferenceService preferenceService;

    @PostMapping("/decay")
    public Result triggerDecay(@RequestParam(value = "daysOffset", defaultValue = "0") int daysOffset) {
        int safeOffset = Math.max(0, Math.min(daysOffset, 365));
        LocalDateTime ref = LocalDateTime.now().plusDays(safeOffset);
        UserPreferenceService.DecaySummary summary = preferenceService.decayAll(ref);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("scanned", summary.getScanned());
        data.put("updated", summary.getUpdated());
        data.put("removed", summary.getRemoved());
        data.put("affectedUsers", summary.getAffectedUsers());
        return Result.ok(data);
    }
}
