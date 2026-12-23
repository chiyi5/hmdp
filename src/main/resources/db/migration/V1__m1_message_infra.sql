-- M1 消息基础设施：幂等日志、本地消息表、管理操作审计
-- 全部使用 IF NOT EXISTS，可重复执行；由 DbMigrationRunner 在启动时执行。

CREATE TABLE IF NOT EXISTS `tb_message_consume_log` (
  `event_id`       VARCHAR(32) NOT NULL,
  `consumer_group` VARCHAR(64) NOT NULL,
  `consumed_at`    DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`event_id`, `consumer_group`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `tb_outbox` (
  `id`            BIGINT AUTO_INCREMENT PRIMARY KEY,
  `event_id`      VARCHAR(32) NOT NULL,
  `topic`         VARCHAR(64) NOT NULL,
  `tag`           VARCHAR(32) NOT NULL,
  `payload`       JSON        NOT NULL,
  `status`        TINYINT     NOT NULL DEFAULT 0 COMMENT '0待发送 1已发送 2失败',
  `retry_count`   INT         NOT NULL DEFAULT 0,
  `next_retry_at` DATETIME(3) NULL,
  `created_at`    DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  UNIQUE KEY `uk_event_id` (`event_id`),
  KEY `idx_status_retry` (`status`, `next_retry_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `tb_mq_admin_audit` (
  `id`             BIGINT AUTO_INCREMENT PRIMARY KEY,
  `action`         VARCHAR(32) NOT NULL,
  `consumer_group` VARCHAR(64) NOT NULL,
  `event_id`       VARCHAR(32) NULL,
  `message_id`     VARCHAR(64) NULL,
  `operator`       VARCHAR(64) NOT NULL,
  `trace_id`       VARCHAR(64) NULL,
  `result`         VARCHAR(32) NOT NULL,
  `created_at`     DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  KEY `idx_group_created` (`consumer_group`, `created_at`),
  KEY `idx_event` (`event_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
