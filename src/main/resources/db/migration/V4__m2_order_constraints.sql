-- M2 订单表约束
-- 执行前由 DbMigrationRunner 预检重复活跃订单；MySQL 8 的 ALTER 是原子的，
-- 重复数据会导致整条 ALTER 失败，不会留下半成品列。

ALTER TABLE `tb_voucher_order`
  ADD COLUMN `request_id` VARCHAR(32) NULL,
  ADD COLUMN `active_flag` TINYINT
    GENERATED ALWAYS AS (CASE WHEN `status` IN (1, 2, 3) THEN 1 ELSE NULL END) STORED,
  ADD UNIQUE KEY `uk_request_id` (`request_id`),
  ADD UNIQUE KEY `uk_active_user_voucher` (`user_id`, `voucher_id`, `active_flag`),
  ADD KEY `idx_status_create` (`status`, `create_time`);
