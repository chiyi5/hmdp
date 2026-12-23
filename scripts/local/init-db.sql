-- 本机首次建表：导入黑马原始数据，并兼容 MySQL 8 的默认严格模式。
-- 警告：会删除并重建 hmpd 库里的同名表，只在第一次使用时执行。
-- 在 agent 目录下执行（source 用的是相对路径）：
--   mysql -uroot -p --default-character-set=utf8mb4 hmpd -e "source ../scripts/local/init-db.sql"

-- MySQL 8 默认禁止 '0000-00-00' 默认值，原始脚本的 tb_seckill_voucher 会建表失败；只放宽当前连接
SET SESSION sql_mode = 'NO_ENGINE_SUBSTITUTION';
source ../src/main/resources/db/hmdp.sql

-- 去掉零日期默认值，否则项目启动时给这张表加列会再次报错
ALTER TABLE tb_seckill_voucher
    MODIFY begin_time timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '生效时间',
    MODIFY end_time timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '失效时间';

SELECT (SELECT COUNT(*) FROM tb_shop) AS shops,
       (SELECT COUNT(*) FROM tb_user) AS users,
       (SELECT COUNT(*) FROM tb_blog) AS blogs,
       (SELECT COUNT(*) FROM tb_voucher) AS vouchers,
       (SELECT COUNT(*) FROM information_schema.tables
        WHERE table_schema = DATABASE()) AS total_tables;
