-- M7-07 性能调优：高频查询路径索引补齐（重复执行由 DbMigrationRunner 忽略 1061 幂等）

-- 1. Agent 店铺搜索：按分类 + 评分 + 销量倒序（InternalAgentReadService.searchShops）
ALTER TABLE `tb_shop` ADD INDEX `idx_type_score_sold` (`type_id`, `score`, `sold`);

-- 2. Agent 价格筛选与排序：按人均价格过滤/排序
ALTER TABLE `tb_shop` ADD INDEX `idx_avg_price` (`avg_price`);

-- 3. 商铺优惠券查询与 Agent 领券列表：按 shop_id + status 过滤（tb_voucher）
ALTER TABLE `tb_voucher` ADD INDEX `idx_shop_status` (`shop_id`, `status`);

-- 4. RAG 文档分页增量同步：按 shop_id + create_time / update_time 扫描（tb_blog）
ALTER TABLE `tb_blog` ADD INDEX `idx_shop_update` (`shop_id`, `update_time`);
