-- M2 活动初始库存（对账基线）
-- 单独成版本：即使后续订单表约束失败，这一列也已经记录为完成，重试不会重复 ADD COLUMN。

ALTER TABLE `tb_seckill_voucher`
  ADD COLUMN `initial_stock` INT NULL COMMENT '活动初始库存，用于对账';

UPDATE `tb_seckill_voucher` v
SET v.`initial_stock` = v.`stock` + (
  SELECT COUNT(*) FROM `tb_voucher_order` o
  WHERE o.`voucher_id` = v.`voucher_id` AND o.`status` IN (1, 2, 3)
)
WHERE v.`initial_stock` IS NULL;

ALTER TABLE `tb_seckill_voucher`
  MODIFY COLUMN `initial_stock` INT NOT NULL COMMENT '活动初始库存，用于对账';
