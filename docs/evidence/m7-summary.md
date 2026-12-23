# M7 证据索引（Gate G7 签字依据）

日期：2026-12-20

| 验收维度 | 证据文件 | 关键结论 |
| --- | --- | --- |
| **M7-01 Java 全量单测 & JaCoCo 覆盖率** | `m7-mvn-test-final-20261220.log`、`m7-jacoco-final-20261220.csv` | **155 run / 0 fail / 0 error / 2 skip**（BUILD SUCCESS）；核心模块综合行覆盖 **70.4%（1,061/1,507 ≥ 70%）** |
| **M7-01 Python 全量单测 & 覆盖率** | `m7-pytest-final-20261220.log` | **115 passed / 0 failed**；全仓语句覆盖 **80%**（3,252 语句） |
| **M7-02 全量集成测试（4 组件阶段）** | `m7-it-20261220-112200.log` | **PASS=4 / FAIL=0**：真机 RocketMQ+MySQL+Redis `MqReliabilityIT` 5/5 + 双向契约 + RAG 索引检索 + 确认恢复安全 |
| **M7-03 双向契约测试** | `m7-mvn-test-final-20261220.log`、`m7-pytest-final-20261220.log` | 共享 `docs/contracts/*.schema.json`：Java `M7ContractSchemaTest` 3/3 + Python `test_contracts.py` 3/3 全过 |
| **M7-04 全链路压测（调优后）** | `m7-load-20261220-113123.log`、`m7-rag-rebench-20261220.log` | **PASS=3 / WARN=4 / FAIL=0**：秒杀 2,000 并发 **100/100 落单零超卖、0 5xx、三方一致**（吞吐较 M2 提升至 872–1,087 req/s，P50 277ms → 147.6ms）；结果查询 500 并发 0 5xx（P50 24.8ms）；SSE 100 并发 **100/100 完整无截断、0 5xx**；RAG 50 QPS 复测 **500/500、P50 183.5ms / P95 242.5ms (< 300ms 达标)**；混合稳定性 0 错误、JVM Heap 291.8MB → 268.4MB 无泄漏 |
| 首轮压测（定位探活风暴与客户端连接瓶颈） | `m7-load-20261220-112544.log` | 暴露 `AgentBffService.isHealthy()` 100 并发探活超时风暴与 .NET `DefaultConnectionLimit=2` 瓶颈，针对性调优后二轮 0 失败 |
| **M7-05 故障注入 F1–F10（最终轮）** | `m7-fault-20261220-113617.log` | **PASS=10 / FAIL=0**：F1 重复10次1单、F2 消费中断重投、F3 停 Broker 503+库存10→10精准回补、F4 死信收尾、F5 停 Qdrant 降级 `keyword-fallback`、F6 embedding 429、F7 LLM 超时、F8 Redis 清空回源 MySQL、F9 重复确认 409、F10 过期确认 410 全过 |
| 首轮故障注入（定位 F3 异常分类与三态验证） | `m7-fault-20261220-113313.log` | `docker pause` 验证 `202 SENDING_UNKNOWN` 防超卖机制；发现 `MessageProducer.classify` 未将 `RemotingConnectException` 判为 `SEND_FAILED`，修复后 F3 停 Broker 立即 503 并精准回补 |
| **M7-06 安全自查与日志 PII 复核** | `m7-security-audit-20261220-113933.log` | **PASS=6 / WARN=1 / FAIL=0**：无明文密钥、已根治 `com.hmdp.mapper` DEBUG 打印明文手机号问题、10 类提示注入与越权矩阵全拦截、HMAC Nonce 实测运行在 `redis` 多实例模式 |
| **M7-08 统一可观测性看板、告警与 traceId 定位** | `m7-observability-20261220-113717.log` | 5 个 MQ 消费组真实采集正常；F3/F5 注入故障成功触发 3 条告警（5xx > 1%、RAG P95 > 600ms、Qdrant 失败率 > 5%）；人为错误通过 `X-Trace-Id` 1 秒内精准定位到日志行；`/metrics?format=prometheus` 正常导出 |
