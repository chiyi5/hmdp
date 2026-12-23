# M6 证据索引

日期：2026-12-16

| 证据 | 文件 | 结论 |
| --- | --- | --- |
| **真机端到端验收（G6 + G1-B 签字）** | `m6-verify-20261216-102703.log` | **PASS=27 / FAIL=0 / SKIP=0**（真实 DeepSeek `llm=real` + 真实 RocketMQ/MySQL/Redis/Qdrant）：行为消费画像、显式优先级、缓存命中、衰减、领券/秒杀 `interrupt()` 确认流（403/409/410/拒绝）、`traceId` 全链审计还原、每日配额与 429 限流、反馈、隐私清理与 checkpoint 同步删除全过 |
| 首轮真机验收（定位 resume traceId 问题） | `m6-verify-20261216-102436.log` | `PASS=26 / FAIL=1`：定位恢复写操作沿用旧 checkpoint `trace_id`，修复后第二轮 27/27 全绿 |
| Java 全量单测（含 M6 新增 17 项） | `m6-mvn-test-20261216.log` | **138 run / 0 fail / 0 error / 2 skip**（BUILD SUCCESS） |
| Python 全量单测（含 M6 新增 8 项，含 trace_id 复核） | `m6-pytest-20261216.log` | **96 passed / 0 failed** |
| 真机 MySQL V9 迁移 | `target/logs/hmdp-stdout.log` | `V9__m6_memory_audit_write.sql` 在本地 MySQL 8.0 (`hmpd`) 迁移完成 |
