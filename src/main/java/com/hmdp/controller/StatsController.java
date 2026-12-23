package com.hmdp.controller;

import com.hmdp.dto.Result;
import com.hmdp.service.IStatsService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.Resource;

/**
 * 数据统计接口（轻量版）：UV（HyperLogLog）+ DAU（Bitmap）。
 */
@RestController
@RequestMapping("/stats")
public class StatsController {

    @Resource
    private IStatsService statsService;

    @PostMapping("/visit")
    public Result recordVisit(@RequestParam("page") String page, @RequestParam("userId") Long userId) {
        return statsService.recordVisit(page, userId);
    }

    @GetMapping("/overview")
    public Result overview(@RequestParam("page") String page,
                           @RequestParam(value = "date", required = false) String date) {
        return statsService.overview(page, date);
    }
}
