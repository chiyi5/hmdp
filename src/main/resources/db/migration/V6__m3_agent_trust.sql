-- M3 信任边界与内部工具 API
-- 只新增独立表，不改动 M2 已验收的订单/请求表。

CREATE TABLE IF NOT EXISTS `tb_user_voucher` (
  `id`         BIGINT AUTO_INCREMENT PRIMARY KEY,
  `user_id`    BIGINT NOT NULL,
  `voucher_id` BIGINT NOT NULL,
  `status`     TINYINT NOT NULL DEFAULT 1 COMMENT '1已领取 2已使用 3已过期',
  `claimed_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `used_at`    DATETIME(3) NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  UNIQUE KEY `uk_user_voucher` (`user_id`, `voucher_id`),
  KEY `idx_voucher` (`voucher_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `tb_user_preference` (
  `id`         BIGINT AUTO_INCREMENT PRIMARY KEY,
  `user_id`    BIGINT NOT NULL,
  `tag`        VARCHAR(64) NOT NULL,
  `category`   VARCHAR(32) NULL COMMENT '标签分类，M6 画像消费时补齐',
  `weight`     DECIMAL(6,4) NOT NULL DEFAULT 0,
  `source`     VARCHAR(32) NULL COMMENT 'BEHAVIOR/EXPLICIT/DECAY',
  `evidence`   VARCHAR(255) NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  UNIQUE KEY `uk_user_tag` (`user_id`, `tag`),
  KEY `idx_user_weight` (`user_id`, `weight`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `tb_agent_tool_audit` (
  `id`            BIGINT AUTO_INCREMENT PRIMARY KEY,
  `trace_id`      VARCHAR(64) NOT NULL,
  `user_id`       BIGINT NOT NULL,
  `session_id`    VARCHAR(64) NULL,
  `tool`          VARCHAR(64) NOT NULL,
  `http_method`   VARCHAR(8) NOT NULL,
  `path`          VARCHAR(255) NOT NULL,
  `args_summary`  VARCHAR(512) NULL,
  `result_code`   VARCHAR(48) NULL,
  `http_status`   INT NOT NULL,
  `latency_ms`    INT NOT NULL,
  `action_id`     VARCHAR(128) NULL,
  `created_at`    DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  KEY `idx_trace` (`trace_id`),
  KEY `idx_user_created` (`user_id`, `created_at`),
  KEY `idx_tool_created` (`tool`, `created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
