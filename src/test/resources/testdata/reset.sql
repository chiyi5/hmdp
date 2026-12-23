-- 测试数据重置脚本（M0-10）
-- 用途：集成测试/演示前把事务数据清空，保留店铺与券的基础数据。
-- 执行方式示例：
--   mysql -h127.0.0.1 -uroot -p hmpd < src/test/resources/testdata/reset.sql
-- 注意：只用于本地/测试库，禁止对生产库执行。

SET FOREIGN_KEY_CHECKS = 0;

TRUNCATE TABLE tb_voucher_order;
TRUNCATE TABLE tb_blog;
TRUNCATE TABLE tb_blog_comments;
TRUNCATE TABLE tb_follow;
TRUNCATE TABLE tb_sign;

-- 秒杀库存回到演示初始值（按活动实际情况调整）
UPDATE tb_seckill_voucher SET stock = 100;

SET FOREIGN_KEY_CHECKS = 1;
