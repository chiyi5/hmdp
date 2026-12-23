-- M6 记忆、写操作确认与审计补全（M6-09 / M6-10 / M6-11）
-- 单条 ALTER 拆分，配合 DbMigrationRunner 容忍 1060/1061 重复列/索引，保证可重复启动。

ALTER TABLE `tb_agent_tool_audit`
  ADD COLUMN `confirmed_at` DATETIME(3) NULL COMMENT '写操作用户确认时间';

ALTER TABLE `tb_agent_tool_audit`
  ADD COLUMN `is_write` TINYINT NOT NULL DEFAULT 0 COMMENT '1写操作 0读操作';

ALTER TABLE `tb_agent_tool_audit`
  ADD KEY `idx_action_id` (`action_id`);

ALTER TABLE `tb_agent_tool_audit`
  ADD KEY `idx_write_created` (`is_write`, `created_at`);

CREATE TABLE IF NOT EXISTS `tb_agent_write_audit` (
  `id`            BIGINT AUTO_INCREMENT PRIMARY KEY,
  `trace_id`      VARCHAR(64)  NOT NULL,
  `user_id`       BIGINT       NOT NULL,
  `session_id`    VARCHAR(64)  NULL,
  `action_id`     VARCHAR(128) NOT NULL,
  `tool`          VARCHAR(64)  NOT NULL,
  `summary`       VARCHAR(255) NULL COMMENT '操作摘要（脱敏，不含手机号/地址）',
  `approved`      TINYINT      NOT NULL DEFAULT 1 COMMENT '1确认 0拒绝',
  `confirmed_at`  DATETIME(3)  NULL,
  `result_code`   VARCHAR(48)  NULL,
  `http_status`   INT          NULL,
  `latency_ms`    INT          NULL,
  `created_at`    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  UNIQUE KEY `uk_action_tool` (`action_id`, `tool`),
  KEY `idx_trace` (`trace_id`),
  KEY `idx_user_created` (`user_id`, `created_at`),
  KEY `idx_created` (`created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `tb_agent_feedback` (
  `id`          BIGINT AUTO_INCREMENT PRIMARY KEY,
  `user_id`     BIGINT       NOT NULL,
  `session_id`  VARCHAR(32)  NOT NULL,
  `message_id`  VARCHAR(40)  NOT NULL,
  `rating`      TINYINT      NOT NULL COMMENT '1赞 -1踩',
  `comment`     VARCHAR(255) NULL,
  `created_at`  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  UNIQUE KEY `uk_user_message` (`user_id`, `message_id`),
  KEY `idx_session` (`session_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
