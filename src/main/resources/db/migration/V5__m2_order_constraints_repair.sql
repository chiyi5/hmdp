-- M2 订单表约束修复（逐条执行，可重复跑）
-- 背景：V4 把多个 ADD COLUMN / ADD KEY 写在一条 ALTER 里，若上一次已存在其中一列，
--       整条 ALTER 会被 MySQL 拒绝并被迁移器跳过，导致其余列/索引缺失。
-- 这里拆成单条语句，迁移器对 1060/1061 逐条容忍，缺什么补什么。

ALTER TABLE `tb_voucher_order` ADD COLUMN `request_id` VARCHAR(32) NULL;
ALTER TABLE `tb_voucher_order` ADD COLUMN `active_flag` TINYINT
  GENERATED ALWAYS AS (CASE WHEN `status` IN (1, 2, 3) THEN 1 ELSE NULL END) STORED;
ALTER TABLE `tb_voucher_order` ADD UNIQUE KEY `uk_request_id` (`request_id`);
ALTER TABLE `tb_voucher_order` ADD UNIQUE KEY `uk_active_user_voucher` (`user_id`, `voucher_id`, `active_flag`);
ALTER TABLE `tb_voucher_order` ADD KEY `idx_status_create` (`status`, `create_time`);
