-- M2 历史重复活跃订单处理
-- 背景：V3 要创建 uk_active_user_voucher(user_id, voucher_id, active_flag)，
--       历史数据若同一用户同一券有多条 status IN (1,2,3)，ALTER 会整条失败。
-- 处理：保留最早一条，其余标记为已取消（status=4），库存差额需人工确认后再补偿。
-- 执行前建议先备份 tb_voucher_order。

-- 1) 先看有哪些重复（只读）
SELECT user_id, voucher_id, COUNT(*) AS c, MIN(id) AS keep_id
FROM tb_voucher_order
WHERE status IN (1, 2, 3)
GROUP BY user_id, voucher_id
HAVING c > 1;

-- 2) 保留最早一条，其余置为已取消
UPDATE tb_voucher_order o
JOIN (
  SELECT user_id, voucher_id, MIN(id) AS keep_id
  FROM tb_voucher_order
  WHERE status IN (1, 2, 3)
  GROUP BY user_id, voucher_id
  HAVING COUNT(*) > 1
) d ON o.user_id = d.user_id AND o.voucher_id = d.voucher_id
SET o.status = 4, o.update_time = NOW(3)
WHERE o.status IN (1, 2, 3) AND o.id <> d.keep_id;

-- 3) 复查，应返回 0 行
SELECT user_id, voucher_id, COUNT(*) AS c
FROM tb_voucher_order
WHERE status IN (1, 2, 3)
GROUP BY user_id, voucher_id
HAVING c > 1;
