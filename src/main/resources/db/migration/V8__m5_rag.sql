-- M5 RAG 文档索引状态与 FAQ 语料（设计文档 3.7 / 4.7）
-- tb_rag_document 由 Java 维护；Python 通过内部接口回写状态，不直连数据库。
-- tb_rag_faq 是运营整理的问答语料，作为四类文档中的 faq 来源。

CREATE TABLE IF NOT EXISTS `tb_rag_document` (
  `id`           BIGINT AUTO_INCREMENT PRIMARY KEY,
  `doc_type`     VARCHAR(16) NOT NULL COMMENT 'shop/blog/comment/faq',
  `source_id`    BIGINT      NOT NULL,
  `content_hash` CHAR(64)    NOT NULL,
  `version`      BIGINT      NOT NULL DEFAULT 1,
  `chunk_count`  INT         NOT NULL DEFAULT 0,
  `status`       TINYINT     NOT NULL DEFAULT 1 COMMENT '1有效 0删除',
  `updated_at`   DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  UNIQUE KEY `uk_type_source` (`doc_type`, `source_id`),
  KEY `idx_status_updated` (`status`, `updated_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `tb_rag_faq` (
  `id`         BIGINT AUTO_INCREMENT PRIMARY KEY,
  `question`   VARCHAR(255) NOT NULL,
  `answer`     TEXT         NOT NULL,
  `category`   VARCHAR(32)  NOT NULL DEFAULT 'general',
  `status`     TINYINT      NOT NULL DEFAULT 1 COMMENT '1有效 0删除',
  `updated_at` DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  KEY `idx_status_updated` (`status`, `updated_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 初始 FAQ：覆盖券规则、秒杀、订单超时、退款等高频问题。
INSERT IGNORE INTO `tb_rag_faq` (`id`, `question`, `answer`, `category`) VALUES
(1, '优惠券怎么使用？', '在店铺详情页领取优惠券后，下单结算时选择可用的券即可抵扣；每张券有使用门槛和有效期，过期后自动失效。', 'voucher'),
(2, '优惠券可以叠加使用吗？', '同一订单默认只能使用一张优惠券，不能与其他优惠券叠加；具体以券面说明为准。', 'voucher'),
(3, '领过的券在哪里查看？', '进入“我的优惠券”页面可以查看已领取、已使用和已过期的券。', 'voucher'),
(4, '秒杀券为什么显示排队中？', '秒杀采用异步排队：提交后会先返回排队结果，系统按先到先得扣减库存，结果通常在几秒内返回，请勿重复提交。', 'seckill'),
(5, '秒杀重复点击会扣两次钱吗？', '不会。同一用户对同一张秒杀券的重复提交会被幂等拦截，只会生成一笔订单。', 'seckill'),
(6, '订单多久未支付会自动取消？', '秒杀订单创建后 5 分钟内未支付会自动取消，库存会回补，可以重新参与。', 'order'),
(7, '订单取消后优惠券会退回吗？', '未支付订单超时取消时，占用的库存会回补；已使用的优惠券是否退回以活动规则为准。', 'order'),
(8, '如何联系商家？', '店铺详情页提供商家地址与营业时间；如需电话，请在到店前通过平台客服协助联系。', 'shop'),
(9, '评分是怎么计算的？', '店铺评分为用户评价的综合分，满分 5 分；评价数量越多，评分越稳定。', 'shop'),
(10, '可以开发票吗？', '发票由商家提供，请在消费后联系商家开具；平台不直接开具餐饮发票。', 'invoice');
