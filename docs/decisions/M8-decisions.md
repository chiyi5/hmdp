# M8 关键工程决策记录（交付材料）

> 对应计划：`docs/project-plan.md` 第 10 节（M8-01 ~ M8-05）
> 日期：2026-12-21

## D8-01：交付材料集中归档在 `docs/delivery/`，脚本坚持可重复自动验收

- **背景**：M8 交付物既面向求职面试准备（口述稿、44 题问答、已知边界），也面向现场演示与换机复现（演示剧本、重建指南）。如果只停留在纯文本说明，演示和重建极易随时间漂移。
- **决策**：
  1. 全部 5 份交付文档集中落地在 `docs/delivery/`，与 M0–M7 执行报告和 ADR 决策保持清晰分层；
  2. 为 M8-01 与 M8-04 配套可执行自动化脚本：`scripts/reset-demo.ps1`、`scripts/run-demo-m8.ps1`（支持 `-Repeat 3`）、`scripts/verify-clean-rebuild.ps1`（使用隔离临时库 `hmdp_clean_verify` 校验 `hmdp.sql` → `V1`–`V10` 后自动销毁，不污染主库）。

## D8-02：演示话术选用真实种子库可命中的自然查询，不伪造演示专用数据

- **背景**：设计文档 10.5 示例查询为“附近人均 100 以内的火锅”与“蜀香园有什么招牌菜”，而原黑马点评 `hmdp.sql` 种子数据中两家火锅店人均分别为 104 元（海底捞）和 101 元（羊老三炭火锅），且 103茶餐厅（shop 1）与 Mamala（shop 4）拥有最丰富的探店博客菜品语料。
- **决策**：演示脚本直接采用真实库高命中查询——推荐用「附近人均 120 以内的火锅」（一次命中 2 家火锅店卡片），RAG 用「103茶餐厅有什么招牌菜和评价？」（一次命中 6 条来源胶囊与 `[n]` 引用），领券用 `tb_voucher.id=1`（50元代金券），秒杀由 `reset-demo.ps1` 维护幂等演示秒杀券「城觅演示秒杀券」（库存 50、窗口 7 天有效）。全链路 100% 跑真实数据，零硬编码假返回。

## D8-03：干净库验证通过 UTF-8 标准输入流导入 SQL，彻底兼容 Windows 中文路径与 MySQL 8.0

- **背景**：真机运行 `verify-clean-rebuild.ps1` 时发现，Windows 下 `mysql.exe -e "SOURCE <含中文绝对路径>"` 会因 ANSI/OEM 路径编码问题报 `error: 2`；且旧版 `hmdp.sql` 含 `'0000-00-00 00:00:00'` 默认值在 MySQL 8.0 默认 `NO_ZERO_DATE` 下会失败。
- **决策**：校验脚本通过 `ProcessStartInfo` 以 UTF-8 标准输入流喂给 `mysql.exe`，并在会话头部显式执行 `SET SESSION sql_mode=''; SET NAMES utf8mb4;`，与 Java `DbMigrationRunner` 行为完全一致。

## D8-04：诚实边界原则（绝不包装“未做项”）

- **决策**：在 `known-limitations-and-roadmap.md` 中严格用两张独立表格拆分「刻意不引入的设计取舍（ES/Milvus/微服务/Python直连MQ）」与「当前未实现功能/技术限制（支付闭环、管理端 UI、真实 `DASHSCOPE_API_KEY` 语义基线、`MemorySaver` 单进程限制、Spring Boot 2.3.12 CVE 债、单机同跑尾延迟边界）」，所有对外指标（如 M4 首字 492ms 口径、M5 `embedding=mock` 口径）均保持 100% 透明。
