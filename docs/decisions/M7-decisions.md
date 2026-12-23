# M7 关键工程决策记录（加固与验证）

> 对应计划：`docs/project-plan.md` 第 9 节（M7-01 ~ M7-08）；设计基线：`docs/backend-agent-design.md` 第 8 / 10 节
> 日期：2026-12-20

## D7-01：覆盖率工具链与 JDK 25 / 中文路径兼容

- **背景**：项目位于含中文字符路径（`D:\BaiduNetdiskDownload\资料\hm-dianping`），且本机运行在 JDK 25.0.3 上（源码目标保持 Java 8）。JaCoCo 0.8.12 在 JDK 25 上插桩 `java.base` 会导致 forked JVM 异常退出，且 Surefire 传递含中文路径的 `destfile` 会乱码。
- **决策**：升级 `jacoco-maven-plugin` 至 **0.8.14**（原生支持 JDK 25），并将 `destFile`/`dataFile` 固定为 `${java.io.tmpdir}/hmdp-jacoco.exec`（纯 ASCII 路径）；Python 侧安装 `pytest-cov` 与 `jsonschema`。
- **结果**：Java 154 项单测与 Python 114 项单测均可离线快速出精确行/语句覆盖率报告，Java 核心模块综合行覆盖 **70.2%**，Python 全仓 **80%+**。

## D7-02：秒杀接单热路径性能调优（M7-07）

- **发现的瓶颈**：
  1. `VoucherOrderServiceImpl` 每次请求都执行 `seckillVoucherService.getById(voucherId)` 查时间窗，2,000 并发全部穿透 MySQL；
  2. `resolveExisting` 在 Redis `reqmap` 未命中时（即所有新用户的首次合法请求）每次都查 MySQL `findLatestActive`，产生 2,000 次无效读；
  3. 每次请求在 `preDeduct` 之前还先多做一次 `ensureStock` 的 Redis GET，写缓存 `saveQueued + expire + bindRequest` 占 3 次串行 Redis RTT；
  4. 默认 Lettuce 连接池 `max-active=10`、HikariCP `maximum-pool-size=20` 在 200+ 并发下排队严重。
- **决策**：
  1. 秒杀券时间窗增加 **5 秒本地短缓存**（`ConcurrentHashMap`，容量上限 1024 防膨胀）；
  2. 热路径仅查 Redis `reqmap` → 直接执行 Lua `preDeduct`，**仅在 Lua 返回 `-1`（Redis 丢失/未预热）或 `-3`（并发重复）时才回源 MySQL**，兼顾平时 0 无效 MySQL 读与 F8 Redis 清空自愈；
  3. 新增 `SeckillCacheService.saveQueuedAndBind()` 使用 **Redis Pipeline** 将 `HMSET + EXPIRE + SETEX` 合并为 **1 次 RTT**；
  4. 调优 Tomcat（`max=200, accept-count=500`）、HikariCP（`max=32, min-idle=4`）、Lettuce（`max-active=32, max-idle=32, min-idle=4`）与 `SeckillOrderConsumer` 消费线程数（`20 -> 32`）。

## D7-03：Agent 读工具 N+1 消除与高频查询索引补齐（M7-07）

- **决策**：
  1. `InternalAgentReadService.loadVouchers()` 原逐条调用 `seckillVoucherService.getById`（N+1 SQL），改为一次 `listByIds(seckillIds)` 批量加载并按 Map 填充；
  2. 修复 `DbMigrationRunner` 迁移脚本按版本号自然数字排序（解决 `V10` 字典序排在 `V1` 后的隐患），容忍精简测试库（`hmdp_it`）执行纯 `ALTER TABLE ... ADD INDEX` 时表不存在（1146），并在迁移会话执行 `SET SESSION sql_mode = ''` 兼容 MySQL 8.0 默认 `NO_ZERO_DATE` 严格模式对旧表 `tb_seckill_voucher` 执行 `ALTER TABLE`；
  3. 新增 `V10__m7_performance_indexes.sql` 补齐 `tb_shop(type_id, score, sold)`、`tb_shop(avg_price)`、`tb_voucher(shop_id, status)`、`tb_blog(shop_id, update_time)` 四条热路径索引。

## D7-04：Python 多实例安全加固与 RAG 漂移/检索调优（M7-06 / M7-07）

- **HMAC Nonce 多实例防重放**（解决 M4 遗留项）：`HmacVerifier` 新增可选 Redis 后端（`HMAC_NONCE_REDIS_URL`，原子执行 `SET agent:hmac:nonce:{nonce} 1 EX {ttl} NX`），Redis 不可用或未配置时自动降级为进程内锁字典并记录告警日志，避免单点阻塞。
- **BM25 长期增量漂移治理**（解决 M5 遗留项）：`Bm25Encoder` 跟踪 `observed_since_fit`，`RagIndexer` 在增量同步累计达 `BM25_REBALANCE_EVERY`（默认 50）时自动用 `KeywordIndex` 全量文本重算 `df`/`avgdl` 并落盘。
- **Qdrant 与 HTTP 连接池调优**：`QdrantKnowledgeStore` 支持可配置 `QDRANT_HNSW_EF`（默认 64，remote 模式传入 `SearchParams`）；`JavaToolClient` 配置 `httpx.Limits(max_connections=100, max_keepalive_connections=40)` 支撑 100 并发 SSE 与 50 QPS RAG 检索。
- **提示注入防护加固**：`guards.py` 扩展中英文越狱、跳过确认、伪造 `user_id`、套取系统提示词与密钥泄露规则，并对输出中的手机号、身份证、邮箱、Bearer JWT、`sk-` Key 统一脱敏。

## D7-05：共享 JSON Schema 双向契约校验（M7-03）

- **决策**：在 `docs/contracts/` 下维护 `internal-api.schema.json`、`mq-envelope.schema.json`、`sse-events.schema.json` 三份唯一事实契约；Java（`M7ContractSchemaTest`）与 Python（`agent/tests/test_contracts.py` + `jsonschema` + `/openapi.json`）各自读取同一份 Schema 做双向序列化/事件流校验，并在负向用例中验证字段漂移与 MQ `version != 1` 时立刻失败。
- **价值**：首次运行契约测试即捕获并固化了 `ShopSummary.shopId` 与 `VoucherSummary.voucherId` 字段名对齐问题。

## D7-06：三链路可观测性与错误 100% 强制采样（M7-08）

- **决策**：
  1. Java 新增 `AgentMetrics` + 扩展 `SeckillMetrics`（补齐 `hmdp.seckill.accept.duration` / `consume.duration` / `hmdp.agent.*` / `hmdp.rag.sync` / `hmdp.http.requests`）；
  2. `TraceIdFilter` 支持 `hmdp.trace.sample-rate` 采样控制，同时对 `status >= 500` 或抛出异常的请求**强制 100% 落结构化错误日志（含 `traceId`）**，保障任意失败请求 1 分钟内定位；
  3. Python 新增 `AgentMetricsCollector` 与 `GET /metrics`（JSON 看板 + `?format=prometheus` 导出）；
  4. 提供统一看板告警脚本 `scripts/check-observability.ps1` 覆盖设计文档 8.6 全部 5 条告警阈值。

## D7-07：真机压测与故障注入驱动的 4 项二次加固

- **Java↔Python 双向探活去风暴**：首轮 100 并发 SSE 暴露 `AgentBffService.isHealthy()` 同步调用 Python `/health`（后者反查 Java `/actuator/health`）导致 100% 探活超时 → Java 侧改为 3s 单飞健康缓存 + `Proxy.NO_PROXY`，Python 侧提供 `/health?shallow=1` 与 5s 依赖缓存，100 并发 SSE 恢复 100/100 完整返回。
- **RAG 50 QPS 检索链路去阻塞**：`QdrantKnowledgeStore.active_collection()` 增加 30s 别名缓存（切换别名即时失效）、`MockEmbeddingProvider._vector` 与 `sparse.tokenize` 增加 LRU 缓存、屏蔽 `httpx`/`httpcore` 同步 INFO 日志，50 QPS 检索 P95 从 979.4ms 降至 **242.5ms（< 300ms 达标）**。
- **F3 三态发送异常精准分类**：真机停 Broker 演练发现 `RemotingConnectException` 原被误归类为 `SEND_UNKNOWN` → `MessageProducer.classify` 将 `RemotingConnectException` / `ConnectException` / `No route info` 归类为确定未入队 `SEND_FAILED`（秒杀立刻返回 503 并安全回补库存），继续将 `RemotingTimeoutException` 保留在 `SEND_UNKNOWN`（防超卖），并补齐 `MessageProducerTest`。
- **MyBatis PII 日志防泄露**：M7-06 日志扫描发现 `com.hmdp: debug` 会把 `tb_user.phone` 明文 SQL 参数打进 `hmdp.log` → 将 `com.hmdp.mapper` 日志级别显式收紧为 `INFO`，兼顾 PII 合规与高并发日志 I/O 减负。
