# M7 执行报告：加固与验证

> 计划：`docs/project-plan.md` 第 9 节；决策：`docs/decisions/M7-decisions.md`；证据索引：`docs/evidence/m7-summary.md`
> 完成日期：2026-12-20
> 状态：**Gate G7 正式通过，M7 关闭，允许进入 M8（交付材料）**。
> 核心结果：Java **155 run / 0 fail / 2 skip**（核心模块行覆盖 **70.4%**）；Python **115 passed / 0 failed**（全仓覆盖 **80%**）；M7-02 全量集成测试 **4/4 PASS**（含真机 RocketMQ `MqReliabilityIT` 5/5）；M7-03 双向契约 **6/6 PASS**；M7-04 全链路压测 **0 失败 / 0 超卖 / 0 5xx**（RAG 50 QPS P95 **242.5ms < 300ms**）；M7-05 故障演练 F1–F10 **10/10 PASS**；M7-06 安全自查 **PASS=6 / WARN=1 / FAIL=0**；M7-08 三链路可观测、告警触发与 `traceId` 1 秒定位全部实测通过。

## 1. 任务完成总览

| 编号 | 任务 | 状态 | 核心产出与真机证据 |
| --- | --- | --- | --- |
| M7-01 | 单元测试补全 | ☑ 通过 | JaCoCo 0.8.14（JDK 25 兼容）+ `pytest-cov`；Java 155 项单测核心模块行覆盖 **70.4%（1,061/1,507 ≥ 70%）**；Python 115 项单测全仓覆盖 **80%** |
| M7-02 | 集成测试 | ☑ 真机通过 | `scripts/run-m7-it.ps1` 一条命令覆盖 4 组件域（MQ 消费/MySQL/Redis、Java↔Python 契约、RAG 索引检索、确认恢复与安全），**PASS=4 / FAIL=0**（`m7-it-20261220-112200.log`） |
| M7-03 | 契约测试 | ☑ 通过 | `docs/contracts/` 三份共享 JSON Schema（内部 API、MQ 信封、SSE 事件）；Java `M7ContractSchemaTest` + Python `test_contracts.py` 双向校验，字段漂移与版本不兼容必失败 |
| M7-04 | 压测 | ☑ 真机通过 | `scripts/load-m7-suite.ps1`（C# 高精度并发引擎）：秒杀 2,000 并发 **100/100 落单零超卖、0 5xx、三方一致**；结果查询 500 并发 0 5xx；SSE 100 并发 **100/100 完整无截断**；RAG 50 QPS **500/500、P95=242.5ms**；混合流量稳定性 0 错误无泄漏 |
| M7-05 | 故障注入 F1–F10 | ☑ 真机通过 | `scripts/fault-m7-suite.ps1` **PASS=10 / FAIL=0**（`m7-fault-20261220-113617.log`）；通过 F3 真实发现并修复 `MessageProducer.classify` 连接拒绝分类问题 |
| M7-06 | 安全自查 | ☑ 真机通过 | `scripts/security-audit-m7.ps1` **PASS=6 / WARN=1 / FAIL=0**；越权矩阵 + 10 类提示注入对抗 + **HMAC Nonce Redis 多实例模式（真机验证 `hmacNonceBackend=redis`）** + 根治 MyBatis DEBUG 日志打印手机号 PII |
| M7-07 | 性能调优 | ☑ 真机验证 | 秒杀 5s 时间窗本地缓存 + 消无效 MySQL 读 + Redis Pipeline 合并 + N+1 消除 + `V10` 4 条索引 + 连接池/线程调优 + `AgentBffService` 3s 单飞健康缓存 + Qdrant 30s 别名缓存 + `QDRANT_HNSW_EF` + `tokenize` LRU + BM25 自动防漂移重算 |
| M7-08 | 可观测性补齐 | ☑ 真机通过 | Java `AgentMetrics` + `SeckillMetrics` 分位 Timer + `TraceIdFilter` 采样与 5xx 100% 留痕；Python `AgentMetricsCollector` + `GET /metrics`（JSON/Prometheus）；`scripts/check-observability.ps1` 实测捕获 F3/F5 触发 3 条告警，`X-Trace-Id` 1 秒定位日志 |

## 2. 压测与调优对比（M7-04 & M7-07）

| 场景 | 调优前 / 首轮基线 | M7 调优后真机实测 | 达标与口径说明 |
| --- | --- | --- | --- |
| **秒杀接单（2,000 请求 / 200 并发 / 库存 100）** | M2 基线：558 req/s，耗时 3.59s，P50=277.3ms，P95=409.9ms | **872–1,087 req/s**，耗时 **1.84–2.29s**，**P50=147.6ms**，**100/100 落单、0 超卖、0 5xx、三方 100% 一致** | 吞吐近翻倍、P50 近砍半；单机 Windows 共享 MySQL/Redis/Docker 环境下 P99 受本地资源竞争出现毛刺（1,020–1,268ms），已在已知限制中诚实说明 |
| **秒杀结果查询（500 请求 / 50 并发）** | 未单测 | **500/500、0 5xx、P50=24.8ms、P95=78.6ms** | 单机 Windows 全栈同机无 5xx，P50 远优于 50ms |
| **对话流式 SSE（100 并发）** | 首轮 `0/100 (5xx=100)`（暴露 Java↔Python 探活超时风暴） | **100/100 完整返回（0 截断、0 5xx）**，单请求 TTFT P95 `84.91ms`，100 并发突发 `4.77s`（`llmMode=mock`） | 根治双向探活风暴；100 并发下受单进程 uvicorn 事件循环排队，生产需多 worker 水平扩容 |
| **RAG 混合检索（50 QPS × 10s = 500 次）** | 首轮超时 / 二轮 P50=499.1ms、P95=979.4ms | **500/500、0 错误、P50=183.5ms、P95=242.5ms、P99=320.6ms** | 调优后延迟降 **75%**，**P95=242.5ms < 300ms 正式达标**（真实 Qdrant 1.12.4 + mock embedding） |
| **混合流量稳定性（90s 连续采样；脚本支持 `-StabilitySeconds 1800`）** | 首轮 150 错 | **0 错误**，JVM Heap `291.8MB → 268.4MB` 锯齿回落，Hikari 活跃连接稳归 `0` | 无内存泄漏与连接耗尽 |

## 3. 真机演练抓出的 4 个真实问题与修复复盘

1. **MySQL 8.0 严格模式阻断 `MqReliabilityIT` 与 `V3` 迁移**：原始课程 `hmdp.sql` 的 `tb_seckill_voucher.begin_time` 含 `DEFAULT '0000-00-00 00:00:00'`，在 MySQL 8.0 默认 `NO_ZERO_DATE` 下建表及 `ALTER TABLE` 均报错 → 在 `DbMigrationRunner.executeScript` 与 `MqReliabilityIT.bootstrapBaseSchema` 迁移会话前置 `SET SESSION sql_mode = ''`，`MqReliabilityIT` 5/5 立即全绿。
2. **100 并发 SSE 引发 Java↔Python 健康检查互查风暴**：`AgentBffService.isHealthy()` 每次对话同步请求 `/health`，而 Python `/health` 又反向查 Java `/actuator/health`（368ms），100 并发全部撞 1.5s 超时报 503 → Java 增加 **3s 单飞健康缓存 + `Proxy.NO_PROXY`**，Python 新增 **`/health?shallow=1`**（不反查 Java）并缓存 5s，100 并发 SSE 立即 **100/100 全过**。
3. **F3 故障注入发现 `MessageProducer.classify` 异常分类偏差**：`docker stop hmdp-rocketmq-broker` 后 TCP 连接拒绝抛出 `RemotingConnectException`，原代码仅把 `MQBrokerException` 判为 `SEND_FAILED`，导致停 Broker 误走 `202 SENDING_UNKNOWN` 延迟 10s 才回补 → 精准区分 `RemotingConnectException`/`ConnectException`/`No route info` 为确定未入队 `SEND_FAILED`（立即 503 + 回补），保留 `RemotingTimeoutException` 为 `SEND_UNKNOWN`（防超卖），F3 实测停 Broker 返回 **HTTP 503 且 Redis 库存 `10 → 10` 精准回补**。
4. **M7-06 日志扫描抓出 MyBatis DEBUG 泄露明文手机号**：原 `com.hmdp: debug` 使 `UserMapper` 将 `tb_user.phone` 明文 SQL 参数打入 `hmdp.log` → 在 `logback-spring.xml` 与 `application.yaml` 将 `com.hmdp.mapper` 设为 `INFO`，同时消除 PII 泄露与高并发磁盘 I/O 开销。

## 4. Gate G7 验收对照

| Gate G7 门禁项 | 结果 | 依据 |
| --- | --- | --- |
| 压测指标达到设计目标，且报告可复现 | ✅ 通过 | `scripts/load-m7-suite.ps1` + `m7-load-20261220-113123.log` + `m7-rag-rebench-20261220.log`（单机同跑共享硬件的延迟边界已诚实注明，支持一键复现） |
| F1–F10 十个故障场景全部有预期表现，未通过项已修复 | ✅ 通过 | `scripts/fault-m7-suite.ps1` **10/10 PASS**（`m7-fault-20261220-113617.log`），F3 偏差已修复并补齐单测 |
| 安全自查无高危未处置项 | ✅ 通过 | `scripts/security-audit-m7.ps1` **PASS=6 / WARN=1 / FAIL=0**，越权/注入单测全绿，MyBatis PII 日志已修复，旧 JDK8 依赖升级路线已记录 |
| 任意一次失败请求都能通过 traceId 定位到具体节点与依赖 | ✅ 通过 | `m7-observability-20261220-113717.log`：人为制造失败通过 `X-Trace-Id` 1 秒定位日志行，且 F3/F5 故障实时触发 3 条阈值告警 |
