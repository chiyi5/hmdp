# M8 证据索引（Gate G8 签字依据）

日期：2026-12-21

| 验收维度 | 证据文件 / 交付物 | 关键结论 |
| :--- | :--- | :--- |
| **M8-01 连续 3 轮 5 分钟演示演练（真机）** | `m8-demo-3runs-20261221-093547.log` | 真实 DeepSeek（`llmMode=real`）+ RocketMQ 5.3.1 + Qdrant 1.12.4 + MySQL 8.0 + Redis + Nginx：**轮次=3 / 失败轮次=0 / PASS=30 / FAIL=0**；3 轮耗时分别为 **12.1s / 14.1s / 10.9s**，每轮均覆盖一键重置 → 登录 → 推荐（`shop_list=2`）→ RAG（`sources=6` + `[n]` 引用）→ 领券确认（`ok=true`）→ 秒杀排队落单（`CREATED`）→ 重复点击同 `requestId` → 日志关联命中 → 三方一致性通过 |
| **M8-04 干净环境重建与迁移校验（真机）** | `m8-clean-rebuild-20261221-093542.log` | **PASS=15 / WARN=0 / FAIL=0**：前置软件 5/5 就绪、交付文件与双 RSA 密钥完整、独立空库 `hmdp_clean_verify` 从零导入 `hmdp.sql` + `V1`–`V10` 全部 **20 张核心表** + 10 条 FAQ + **4/4 条 V10 热路径索引**全部就绪并自动清理、Nginx SSE 就绪、Java/Python/Qdrant 健康与 `/shop/1` 核心读冒烟全绿 |
| **双端单测回归（M8 交付期复核）** | 本机执行记录（2026-12-21） | Java `mvn -B -o test`：**155 run / 0 fail / 0 error / 2 skip（BUILD SUCCESS）**；Python `pytest -q`：**115 passed / 0 failed**；3 个新建 `.ps1` 脚本均带 UTF-8 BOM 且 PowerShell 5.1 语法解析 0 错误 |
| **M8-01 ~ M8-05 五份交付文档** | `docs/delivery/demo-script.md`<br>`docs/delivery/architecture-walkthrough.md`<br>`docs/delivery/interview-qa.md`<br>`docs/delivery/env-rebuild-guide.md`<br>`docs/delivery/known-limitations-and-roadmap.md` | 涵盖 5 分钟剧本与 6 类应急预案、三张核心 Mermaid 架构图 + 10 分钟/3 分钟口述稿、44 题面试问答 + 3 轮模拟面试记录、7 步重建 + 12 条真机排障、诚实边界清单与 P0/P1/P2 演进路线 |
