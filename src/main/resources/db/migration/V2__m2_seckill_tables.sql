-- M2 秒杀结果与对账表
-- V2：只新增独立表，不改动既有业务表，失败影响面最小。

CREATE TABLE IF NOT EXISTS `tb_seckill_request` (
  `request_id` VARCHAR(32) NOT NULL,
  `user_id`    BIGINT      NOT NULL,
  `voucher_id` BIGINT      NOT NULL,
  `status`     TINYINT     NOT NULL COMMENT '0排队 1成功 2失败 3取消 4发送未知',
  `order_id`   BIGINT      NULL,
  `reason`     VARCHAR(64) NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`request_id`),
  KEY `idx_user_voucher` (`user_id`, `voucher_id`),
  KEY `idx_status_created` (`status`, `created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `tb_reconcile_log` (
  `id`          BIGINT AUTO_INCREMENT PRIMARY KEY,
  `voucher_id`  BIGINT      NOT NULL,
  `redis_stock` INT         NOT NULL,
  `mysql_stock` INT         NOT NULL,
  `order_count` INT         NOT NULL,
  `diff_type`   VARCHAR(32) NOT NULL,
  `action`      VARCHAR(32) NOT NULL,
  `created_at`  DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  KEY `idx_voucher_created` (`voucher_id`, `created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
