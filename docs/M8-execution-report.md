# M8 执行报告：交付材料（项目收官）

> 计划：`docs/project-plan.md` 第 10 节；决策：`docs/decisions/M8-decisions.md`；证据索引：`docs/evidence/m8-summary.md`
> 完成日期：2026-12-21
> 状态：**Gate G8 正式通过，M8 关闭。全项目 9 个里程碑（M0–M8）、93 / 93 项任务全部完成并通过真机门禁验收。**
> 核心结果：M8-01 真实 DeepSeek（`llmMode=real`）+ RocketMQ + Qdrant + MySQL 8.0 + Redis + Nginx **连续 3 轮 5 分钟演示 0 翻车（PASS=30 / FAIL=0，单轮 10.9–14.1s）**；M8-04 独立空库 `hmdp_clean_verify` 从零导入 `hmdp.sql` + `V1`–`V10` 全量迁移与全栈重建校验 **PASS=15 / WARN=0 / FAIL=0**；Java **155 run / 0 fail / 2 skip**、Python **115 passed / 0 failed** 回归全绿。

---

## 1. 任务完成总览

| 编号 | 任务 | 状态 | 核心产出与真机证据 |
| :--- | :--- | :---: | :--- |
| M8-01 | 演示脚本 | ☑ 真机通过 | `scripts/reset-demo.ps1`（一键幂等复位演示账号/普通券/秒杀券库存/Redis/RAG）、`scripts/run-demo-m8.ps1`（6 步端到端 3 连自动演练）、`docs/delivery/demo-script.md`（5 分钟现场剧本 + 6 类应急话术）；真机 `llmMode=real` 连续 3 轮 **PASS=30 / FAIL=0**（`m8-demo-3runs-20261221-093547.log`） |
| M8-02 | 架构讲解稿 | ☑ 完成 | `docs/delivery/architecture-walkthrough.md`：总体架构、秒杀时序、Agent 状态机三张 Mermaid 核心图（严格对齐 M0–M7 落地实现）+ 按「边界—一致性—降级—取舍」组织的 10 分钟口述全稿 + 3 分钟极速版 + 不看文档自检卡 |
| M8-03 | 面试问答演练 | ☑ 完成 | `docs/delivery/interview-qa.md`：覆盖原设计 32 题（Q1–Q32，按“结论→机制→备选与代价→实测证据”重构为 2 分钟结构化回答）+ 「量级×10」「换模型」「多实例部署」三类 12 道深度追问（Q33–Q44）+ 3 轮模拟面试复盘记录 |
| M8-04 | 环境重建说明 | ☑ 真机通过 | `docs/delivery/env-rebuild-guide.md`（前置软件、端口、环境变量、Compose、数据库从零迁移、Nginx SSE、12 条真机排障手册）+ `scripts/verify-clean-rebuild.ps1`；独立临时库 `hmdp_clean_verify` 实测 `hmdp.sql` → `V1`–`V10` 20 张核心表与 4/4 热路径索引全绿，全栈校验 **PASS=15 / WARN=0 / FAIL=0**（`m8-clean-rebuild-20261221-093542.log`） |
| M8-05 | 已知问题与演进 | ☑ 完成 | `docs/delivery/known-limitations-and-roadmap.md`：明确区分「刻意不引入的设计取舍（4 项）」与「当前未实现功能（5 项）/ 技术限制（8 项）」，绝不把“没做”包装成“设计选择”，并给出与 ADR 一致的 P0/P1/P2 演进路线 |

---

## 2. 真机验证过程与发现的两个真实脚本细节

1. **Windows 中文路径下 `mysql.exe SOURCE` 编码失败（已修复）**：
   - 首轮运行 `verify-clean-rebuild.ps1` 时，由于仓库位于中文路径 `D:\BaiduNetdiskDownload\资料\hm-dianping`，`mysql.exe -e "SOURCE D:/.../hmdp.sql"` 报 `error: 2`（找不到文件）。
   - **修复**：改为通过 `.NET ProcessStartInfo` 以 UTF-8 无 BOM `StandardInput` 流直接喂给 `mysql.exe`（前置 `SET SESSION sql_mode=''; SET NAMES utf8mb4;`），彻底规避 Windows ANSI/OEM 代码页与 MySQL 8.0 `NO_ZERO_DATE` 问题。
2. **V10 索引命名核对（已对齐）**：
   - 首轮干净库迁移后校验发现 `V10__m7_performance_indexes.sql` 实际创建的索引名为 `idx_type_score_sold`、`idx_avg_price`、`idx_shop_status`、`idx_shop_update`；对齐后干净库校验 **15/15 PASS**，且自动清理临时库 `hmdp_clean_verify`，零残留污染主库 `hmpd`。

---

## 3. Gate G8 验收对照

| Gate G8 门禁项 | 结果 | 依据 |
| :--- | :---: | :--- |
| 5 分钟演示可稳定复现，数据可重置 | ✅ 通过 | `scripts/reset-demo.ps1` + `scripts/run-demo-m8.ps1 -Repeat 3` 真机（真实 DeepSeek + RocketMQ + Qdrant）连续 3 轮 **30/30 PASS、0 翻车**（`docs/evidence/m8-demo-3runs-20261221-093547.log`） |
| 架构讲解不依赖逐页念文档，能围绕边界与取舍展开 | ✅ 通过 | `docs/delivery/architecture-walkthrough.md`（三图 + 10 分钟/3 分钟双版本 + 三条边界/三个取舍/四组硬数字自检卡）与 `docs/delivery/interview-qa.md`（44 题 + 3 轮模拟面试复盘） |
| 干净环境可按文档重建并跑通核心链路 | ✅ 通过 | `docs/delivery/env-rebuild-guide.md` + `scripts/verify-clean-rebuild.ps1` 实测 **PASS=15 / WARN=0 / FAIL=0**（`docs/evidence/m8-clean-rebuild-20261221-093542.log`） |
| 已知问题清单诚实、具体，不把“没做”包装成“设计选择” | ✅ 通过 | `docs/delivery/known-limitations-and-roadmap.md` 严格拆分“刻意非目标”与“未做功能/技术限制”，如实披露 mock embedding 口径、Spring Boot 2.3.12 CVE 升级债、`MemorySaver` 单进程限制与单机压测尾延迟边界 |
