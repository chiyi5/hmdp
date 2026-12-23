package com.hmdp.service;

import com.hmdp.dto.Result;

public interface IStatsService {
    /** 记录一次访问：HyperLogLog 统计 UV，Bitmap 统计 DAU。 */
    Result recordVisit(String page, Long userId);

    /** 概览：返回指定页面的 UV 与指定日期的 DAU。 */
    Result overview(String page, String date);
}
