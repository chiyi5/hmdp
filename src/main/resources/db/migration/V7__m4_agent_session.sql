-- M4 Agent 会话与消息（设计文档 3.7 / 4.3）
-- 只新增独立表；会话归属与历史消息由 Java BFF 负责，Python 不直连数据库。

CREATE TABLE IF NOT EXISTS `tb_agent_session` (
  `id`         BIGINT AUTO_INCREMENT PRIMARY KEY,
  `session_id` VARCHAR(32) NOT NULL,
  `user_id`    BIGINT      NOT NULL,
  `title`      VARCHAR(64) NULL,
  `status`     TINYINT     NOT NULL DEFAULT 1 COMMENT '1活跃 0归档',
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  UNIQUE KEY `uk_session_id` (`session_id`),
  KEY `idx_user_updated` (`user_id`, `updated_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `tb_agent_message` (
  `id`         BIGINT AUTO_INCREMENT PRIMARY KEY,
  `message_id` VARCHAR(40) NOT NULL,
  `session_id` VARCHAR(32) NOT NULL,
  `user_id`    BIGINT      NOT NULL,
  `role`       VARCHAR(16) NOT NULL COMMENT 'user/assistant/system',
  `content`    MEDIUMTEXT  NOT NULL,
  `citations`  JSON        NULL,
  `token_in`   INT         NULL,
  `token_out`  INT         NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  UNIQUE KEY `uk_message_id` (`message_id`),
  KEY `idx_session_created` (`session_id`, `created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
