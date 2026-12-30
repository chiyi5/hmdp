# M8-05 已知问题、系统边界与生产演进路线

> 对应计划：`docs/project-plan.md` §10（M8-05）
> 编写原则：**极度诚实、具体可验证，严格区分「刻意不做的设计取舍」与「当前未完成/受限的工程缺口」，绝不把“没做”包装成“设计选择”。**

---

## 一、明确划分：设计取舍 vs 当前未做项 / 实现限制

### 1.1 刻意不引入的架构取舍（与 ADR 保持一致）

以下能力在项目立项时（`docs/backend-agent-design.md` §1.4 & §2.4 ADR-10）即明确列为非目标，原因与替换成本清晰：

| 项目 | 当前替代方式 | 为何当前不引入 | 触发引入的明确阈值 |
| :--- | :--- | :--- | :--- |
| **Elasticsearch** | Qdrant（Dense+BM25）+ MySQL 索引 | 当前语料与商铺规模在万级以内，引入 ES 徒增 JVM 内存与同步链路 | 需要复杂聚合分析（如多维 Facet 统计、高亮拼写纠错）或千万级全文搜索时 |
| **Milvus** | Qdrant 1.12.4 单容器 | Milvus 依赖 etcd + MinIO，本机演示与排障成本过高 | 向量规模突破 500 万–1,000 万 Chunk 或需要跨机房多副本强可用集群时 |
| **微服务拆分 / Nacos / Sentinel / K8s** | Java 单体（业务+BFF）+ Python Agent 两进程 + Redis 限流 | 拆成 5–6 个微服务在单机演示下只增网络抖动与排障成本，不增业务正确性 | 团队人数/发版频率导致单体冲突，或秒杀与商铺需要独立弹性伸缩时 |
| **Python 直连 RocketMQ** | Java 消费 `CONTENT_CHANGED` 后 HTTP 触发 Python 增量索引 | Python RocketMQ 客户端生态弱，消费位点/死信难控（ADR-09） | 仅当未来索引吞吐高到 HTTP 触发成为瓶颈且选用 Python 原生支持的 MQ（如 Kafka）时 |

---

### 1.2 诚实清单：当前未实现的功能与真实工程限制（不美化、不回避）

#### A. 业务功能未做项

| 编号 | 未做项 | 当前真实状态 | 面试如何坦诚表达 |
| :--- | :--- | :--- | :--- |
| **L-01** | **支付、退款与核销闭环** | 秒杀订单创建后停留在 `status=1（未支付）`，5 分钟后超时自动取消回补库存；无真实支付回调、无核销与退款状态机 | “这是明确未实现的业务闭环；我们在单测与 M2 演练中只验证了已支付（`status=2`）订单不会被超时任务误取消，没有伪造支付渠道。” |
| **L-02** | **管理端 Web 页面** | 死信查询/重放、RAG 重建、对账触发、工具/写审计查询、画像衰减全部只有 `/admin/**` HTTP 接口 + PowerShell 脚本，没有管理后台 UI | “为了把精力集中在核心后端与 Agent 边界，运维侧全部用 fail-closed API + 脚本实现，上线生产需补权限 RBAC 和管理后台。” |
| **L-03** | **多城市、多租户与商家后台** | 数据与检索按单城市（杭州）建模，仅在 Qdrant Payload 预留了 `city` 字段；无商家端发券/核销系统 | “当前按单城市 C 端验证，Qdrant 索引已预留 `city` 字段，多城市隔离需补齐数据权限与地理分片。” |
| **L-04** | **普通券库存扣减与核销** | M3 新增 `tb_user_voucher` 保证同一用户同一普通券唯一领取，但原表 `tb_voucher` 无普通券库存列，目前不扣普通券库存 | “秒杀券有完整的 Redis+MySQL 三方库存与对账；普通券目前只防重复领取，若上线限量普通券需加库存字段与扣减逻辑。” |
| **L-05** | **用户评论写路径与关注 Feed 流** | 原黑马点评 `tb_blog_comments` 与 `tb_follow` Controller 为空壳；M5 评论增量同步通过管理端验收接口验证 | “原项目这两块本身是空壳，我们没有为了凑功能硬写一堆 CRUD，而是优先保证了评论聚合 RAG 管道和内容变更同步机制成立。” |

#### B. 技术实现限制与 M0–M7 已知遗留

| 编号 | 限制 / 遗留项 | 具体表现与真机证据 | 影响范围 | 解决方向 |
| :--- | :--- | :--- | :--- | :--- |
| **T-01** | **RAG 评测语料规模与公网重排延迟边界** | 已完成真实 `text-embedding-v3` + `qwen3-rerank` 72 题标定（`my-eval-real-v3.json`：阈值 `0.5`，Recall@5=1.0、MRR=0.9444、越界拒答率=1.0），但 ① 语料为 48 篇合成文档且阈值标定与评测共用同一题集；② 公网调用 Embedding+Rerank 使检索 P95 升至 **450.9ms**（高于本地 300ms 目标）；③ 店内未提及细节题在检索层仅拦 2/12，依赖生成层二道拒答 | 评测指标在自建小规模语料上偏乐观；公网 API 抖动会影响检索尾延迟；重排超时降级为 RRF 时相关性阈值不生效 | 扩充脱敏真实评价独立留出集，对高频热门问题增加语义结果短缓存或私有化部署轻量 Reranker |
| **T-02** | **本地默认 `MemorySaver`，多实例需显式切 `redis`** | 已实现基于标准 Redis（无需额外 `redis-stack` 模块）的 `RedisCheckpointSaver`（`CHECKPOINT_BACKEND=redis`，支持 24h TTL 与跨 Worker `interrupt/resume`），但为保持本地零配置开箱体验，默认仍为 `memory` | 默认单进程重启会丢挂起 `interrupt()`；开启 `uvicorn --workers N` 或多实例前**必须**显式开启 `CHECKPOINT_BACKEND=redis` | 生产启动模板固定注入 `CHECKPOINT_BACKEND=redis` 与 `HMAC_NONCE_REDIS_URL` |
| **T-03** | **旧基座依赖 CVE 警告（M7-06 唯一 WARN）** | 项目延续原黑马点评的 **Spring Boot 2.3.12 + Java 8 目标**（`mysql-connector-java 5.1.47`、`fastjson 1.2.83`、`spring-webmvc 5.2.15` 等均已 EOL） | 安全自查存在 1 条已知 WARN（无明文密钥、无 PII 日志、越权/注入全拦，但底层老版本 jar 需升级） | 生产化必须整体升级至 **JDK 17/21 + Spring Boot 3.2+ + `mysql-connector-j 8.x` + Jackson 替代 Fastjson** |
| **T-04** | **单机 Windows 压测延迟边界** | M7 秒杀 2,000 并发吞吐达 872–1,087 req/s、P50=147.6ms、0 5xx、0 超卖，但本机同跑 MySQL+Redis+Docker+Java+Python+压测器导致 **P99 出现 1,020–1,268ms 毛刺**；100 并发 SSE 突发下**单进程 uvicorn** 事件循环排队使 TTFT 升至 4.77s（单请求 84.9ms） | 单机演示环境硬件争抢导致尾部延迟未达理想生产 P99（<100ms / <2s） | 压测机与被测机物理分离、Python 改为多 worker（gunicorn/uvicorn workers）并水平扩容 |
| **T-05** | **BM25 统计与全量重建的内存/单机限制** | `RagIndexer.rebuild` 将所有文档载入内存再分批写入，`KeywordIndex` 与 `Bm25Encoder` 落本地 JSON 文件（M7 已加每 50 次增量自动防漂移重算） | 万级文档以内运行极快且无压力；10^5+ 文档重建有 OOM 风险且多实例不共享本地 BM25 文件 | 重建改为分页流式消费，Embedding 缓存全面切 `EMBEDDING_CACHE_REDIS_URL`，BM25 统计外置至共享存储 |
| **T-06** | **单机基础设施无高可用** | MySQL 单库、Redis 单节点、RocketMQ 单 Broker 异步刷盘（`ASYNC_MASTER` / `ASYNC_FLUSH`）、Qdrant 单容器 | 演示环境够用；生产环境单节点宕机或磁盘故障存在 RPO/RTO 风险 | 生产需 MySQL 主从+MHA/MGR、Redis Sentinel/Cluster、RocketMQ 主从同步刷盘、Qdrant 多副本集群 |
| **T-07** | **前端无构建链与安全/可观测生产设施** | H5 页面沿用原生 JS + Nginx 静态托管；可观测当前基于 Actuator + Python `/metrics` + PowerShell 告警脚本，未部署 Prometheus/Grafana 集群与全站 HTTPS | 本地演示极简零构建；生产需完善 CI/CD、HTTPS、可视化大盘与值班告警接入 | 指标命名已严格按 Micrometer/Prometheus 规范预留，可直接挂载采集 |
| **T-08** | **首字延迟（492ms）口径限制** | M4 20 题回归首字 P95=492ms 的口径为“首个 `delta` 内容片段（含基于工具结果的确定性 grounding 开场）”，并非纯大模型首 token（DeepSeek 实测 1.0–3.8s） | 仅需口径透明，防止面试时被误解为夸大指标 | 后续可通过流式路由小模型与热点语义缓存进一步压缩纯模型 TTFT |

---

## 二、分阶段生产演进路线（与 M0–M7 决策严格一致）

```mermaid
flowchart LR
  P0["阶段 P0：生产安全与高可用\nJDK 17+/SB 3.x 升级\n默认开启 Redis Checkpointer\nMySQL/Redis/MQ 高可用\nHTTPS + KMS + CI/CD"]
  P1["阶段 P1：RAG 规模化与延迟治理\n真实大规模留出集评测\n流式全量重建 + 共享 BM25\nPython 多 Worker 扩容\nPrometheus + Grafana 看板"]
  P2["阶段 P2：业务闭环与体验升级\n真实支付/退款/核销状态机\n管理端 Web + RBAC\n多城市分片 + 热点库存分桶\n多模态探店（图/语音）"]
  P0 --> P1 --> P2
```

### 优先级 P0（上线生产前必须完成）
1. **消除安全与依赖债**：升级至 JDK 17/21 + Spring Boot 3.x，移除 `fastjson` 1.x 与旧版 MySQL 驱动；全站切 HTTPS；密钥交由 KMS/Vault 托管并支持轮转。
2. **启用 Python 多实例共享状态配置**：生产配置固定开启已实现的 `CHECKPOINT_BACKEND=redis` + `HMAC_NONCE_REDIS_URL`（共用标准高可用 Redis），实现多 Worker / 多实例无粘性水平扩容。
3. **基础设施高可用**：RocketMQ 切主从同步刷盘（`SYNC_MASTER`/`SYNC_FLUSH`），MySQL 主从分离，Redis Cluster/Sentinel，数据库迁移改为发版前置任务（Flyway）避免多实例并发迁移。

### 优先级 P1（规模增长 5–10 倍时推进）
1. **RAG 大规模留出集与流式化**：扩充万级真实探店评测留出集，压缩公网 Rerank 尾延迟；全量重建改为流式分页，Embedding 缓存与 BM25 词频统计外置共享。
2. **接入生产可观测集群**：复用现有 Micrometer 与 Python `/metrics?format=prometheus`，直接接入 Prometheus + Grafana + Alertmanager，接入 OpenTelemetry/Langfuse 做全链路 Trace 采样分析。
3. **秒杀分桶与高并发治理**：将热点秒杀券库存做 Redis/MySQL 分桶消除单行行锁竞争，BFF SSE 网关独立化。

### 优先级 P2（业务深化与差异化演进）
1. **补齐交易闭环与运营后台**：接入模拟/真实支付回调、核销与退款状态机；补齐普通券库存扣减；落地管理端 Web 页面（对账、死信重放、审计回溯、RAG 文档管理）。
2. **多城市与多模态扩展**：激活 Qdrant `city` 过滤与分片策略；接入探店图片理解（多模态菜品识别）与语音输入，同时沿用现有 Java BFF + 委托令牌 + 写确认安全边界。
