# 城觅（hm-dianping）魔改实战：RocketMQ 异步秒杀 + LangGraph Agent & RAG

> **一个面向「Java 后端开发」与「AI Agent 应用开发」双赛道求职 / 进阶同学的实战改造项目**
>
> 在原「黑马点评（Spring Boot + MySQL + Redis）」单体基础上，完成两大工程级改造：
> 1. **高并发后端改造**：引入 **RocketMQ**，将秒杀从「同步三步写」重构为 **「Redis Lua 预扣 + 消息排队 + 消费者幂等落单」**，补齐三态发送、延迟取消、核查兜底、自动安全对账、Outbox 本地消息表与死信重放；
> 2. **企业级边界的 AI Agent 改造**：新增独立 **Python（FastAPI + LangGraph）Agent 服务**，以 Java 为唯一业务与信任边界（BFF + 短期 RSA 委托令牌 + HMAC 防重放 + 审计），编排工具调用与 **Qdrant 稠密 + 稀疏（BM25）RRF 混合检索 + 重排 + 可追溯引用**，对外提供 C 端探店助手。

![Java](https://img.shields.io/badge/Java-8%20%7C%20Spring%20Boot%202.3-orange)
![Python](https://img.shields.io/badge/Python-3.11%2B%20%7C%20FastAPI%20%2B%20LangGraph-blue)
![RocketMQ](https://img.shields.io/badge/RocketMQ-5.3.1-red)
![Qdrant](https://img.shields.io/badge/Qdrant-1.12.4-purple)
![Progress](https://img.shields.io/badge/Progress-M0--M8%20All%20Done%20(9%2F9%20Milestones%20%C2%B7%20100%25)-brightgreen)

---

## 🎯 为什么适合同时找「后端开发 + Agent 开发」的同学？

原版「黑马点评」写进简历容易同质化，且停留在单机同步扣库与基础缓存；而市面上大多数 Agent Demo 又停留在“调个 Prompt / 套壳 LangChain”，缺乏真实的业务权限边界、幂等控制、并发一致性与降级演练。

本项目把**经典后端高并发一致性**与**工程化 AI Agent 编排**放进同一套真实业务系统，每个关键选型都有对应的 **ADR 决策记录、自动化验收脚本与真机证据日志**：

| 面向方向 | 本项目可直接用于简历 & 面试的核心亮点 |
| :--- | :--- |
| **Java 后端开发** | RocketMQ 异步削峰秒杀、Lua 原子预扣与补偿、发送三态（`OK/FAILED/UNKNOWN`）处理、同事务消费幂等表、Outbox 指数退避 + 分布式锁续租、5 分钟延迟取消 + 兜底定时扫描 + 三方自动安全对账、死信查询重放、全链路 `X-Trace-Id` |
| **AI Agent / RAG 开发** | LangGraph 显式状态机（意图路由 / 规划 / 工具并行执行 / 反思重试 / 预算熔断 / 流式生成）、Mock 与真实 DeepSeek 双模式、Qdrant 稠密（通义 v3）+ 稀疏（jieba BM25）RRF 混合检索 + `qwen3-rerank` 重排、越界拒答阈值、`[n]` 编号可追溯引用、零停机别名重建与回滚、60 题自动化评测集 |
| **跨栈架构与安全** | **Java BFF + Python Agent 信任边界**：Python 不对外暴露、不直连 MySQL/Redis/MQ；独立 RSA 短期委托令牌（`aud`/`sub`/`scope`/`jti` + 写操作交易绑定 `act`/`wtool`/`wtgt`）+ 内网 HMAC 时间窗与 nonce 防重放 + `Idempotency-Key` 幂等 + 全链路工具审计 |

---

## 📍 项目当前进度（持续更新）

> **最新更新**：`2026-12-21` ｜ **当前阶段**：**M0–M8 全部 9 个里程碑已圆满收官（Gate G0–G8 全部真机签字通过）**
>
> **总体进度**：计划总计 **93** 项任务（9 个里程碑 M0–M8），已完成真机门禁勾选 **93 / 93（100%）**，源码、自动化脚本、真机证据日志与完整面试/演示交付包已全部归档。

| 里程碑 | 名称 | 状态 | 任务数 | Gate 门禁与实测证据 | 文档与报告 |
| :--- | :--- | :---: | :---: | :--- | :--- |
| **M0** | 环境与工程基线 | ✅ 已完成 | 10/10 | **G0 通过**：一键启动、配置/密钥外部化、全链路 `traceId`；`verify-m0.ps1` **11/11 PASS** | [报告](docs/M0-execution-report.md) · [决策](docs/decisions/M0-decisions.md) |
| **M1** | 消息基础设施 | ✅ 已完成 | 9/9 | **G1-A & G1-B 通过**：统一信封、三态发送、消费幂等、Outbox、死信重放；真机 `MqReliabilityIT` **5/5**；五类业务事件全部完成真机实收实发闭环 | [报告](docs/M1-execution-report.md) · [决策](docs/decisions/M1-decisions.md) · [IT日志](docs/evidence/m1-it-20261123-115424.log) |
| **M2** | 秒杀异步化 | ✅ 已完成 | 13/13 | **G2 证据齐全**：2,000 并发 **100/100 落单零超卖**、三方一致、重复点击/延迟取消/故障注入/对账/前端 202 轮询全部实测通过 | [报告](docs/M2-execution-report.md) · [决策](docs/decisions/M2-decisions.md) · [证据汇总](docs/evidence/m2-summary.md) |
| **M3** | 信任边界与工具 API | ✅ 已完成 | 8/8 | **G3 通过**：委托令牌、越权 401/403 矩阵、5 读 2 写内部接口、幂等与审计；`verify-m3.ps1` **31/31 PASS** | [报告](docs/M3-execution-report.md) · [决策](docs/decisions/M3-decisions.md) · [证据汇总](docs/evidence/m3-summary.md) |
| **M4** | Agent 基础服务 | ✅ 已完成 | 16/16 | **G4 通过**：Mock & DeepSeek 真机均 **17/17 PASS**；20 题回归 **20/20**，工具成功率 **1.0**，首字 P95 **492ms*** | [报告](docs/M4-execution-report.md) · [决策](docs/decisions/M4-decisions.md) · [证据汇总](docs/evidence/m4-summary.md) |
| **M5** | RAG 检索与引用 | ✅ 已完成 | 13/13 | **G5 通过（链路）**：`verify-m5.ps1` **28/28 PASS**；30s 内容变更同步、别名重建回滚；mock 评测 Recall@5 **0.9792** / P95 **15.28ms*** | [报告](docs/M5-execution-report.md) · [决策](docs/decisions/M5-decisions.md) · [证据汇总](docs/evidence/m5-summary.md) |
| **M6** | 记忆与写操作 | ✅ 已完成 | 11/11 | **G6 & G1-B 通过**：真机 `verify-m6.ps1`（真实 DeepSeek `llm=real`）**27/27 PASS**；行为画像消费与 30 天衰减、领券/秒杀 `interrupt()` 确认流（403/409/410/拒绝）、`traceId` 全链写审计、配额限流 429 与 fail-closed、5 卡片聊天页、隐私清理；Java **138** / Python **96** | [报告](docs/M6-execution-report.md) · [决策](docs/decisions/M6-decisions.md) · [证据汇总](docs/evidence/m6-summary.md) |
| **M7** | 加固与验证 | ✅ 已完成 | 8/8 | **G7 通过**：Java **155**（核心覆盖 **70.4%**）/ Python **115**（**80%**）；一键集成测试 **4/4 PASS**（含 RocketMQ `MqReliabilityIT` 5/5）；共享 Schema 双向契约 **6/6**；秒杀 2,000 并发 100/100 零超卖（吞吐翻倍至 872–1,087 req/s）、SSE 100/100 无截断、RAG 50 QPS **P95=242.5ms**；**F1–F10 10/10 PASS**；安全自查 0 FAIL + Redis HMAC nonce + 统一可观测告警看板 | [报告](docs/M7-execution-report.md) · [决策](docs/decisions/M7-decisions.md) · [证据汇总](docs/evidence/m7-summary.md) |
| **M8** | 交付材料 | ✅ 已完成 | 5/5 | **G8 通过**：真实 DeepSeek 连续 3 轮 5 分钟演示 **30/30 PASS（0 翻车）**；干净库从零 `hmdp.sql` → `V1`–`V10` 重建校验 **15/15 PASS**；架构三图+10 分钟口述稿、44 题面试问答（含 3 轮模拟记录）、7 步重建与 12 条排障、诚实已知边界清单全部落地 | [报告](docs/M8-execution-report.md) · [决策](docs/decisions/M8-decisions.md) · [证据汇总](docs/evidence/m8-summary.md) · [交付目录](docs/delivery/) |

> **\*指标口径透明说明（面试务必主动交代）**：
> - **M4 首字 P95 = 492ms**：口径为首个 `delta` 内容片段（含基于工具结果生成的确定性 grounding 开场）；纯模型首 token（TTFT）受外网与 DeepSeek 影响，实测在 1.0–3.8s 波动。
> - **M5 评测指标（Recall@5 = 0.9792）**：当前是在真实 Qdrant 引擎 + `embedding=mock`（确定性哈希）下验证的「切分 → 索引 → RRF 混合检索 → 重排 → 引用」链路基线；真实语义基线待配置 `DASHSCOPE_API_KEY` 跑 `embedding=real` 后补充归档。

---

## 🏗️ 总体架构设计

一句话总结：**Java 管业务与信任边界，Python 管理解与编排，RocketMQ 管削峰与最终一致，Qdrant 管语义与稀疏检索**。

```mermaid
flowchart LR
  subgraph Client["客户端"]
    H5["移动端 H5 / 探店聊天页"]
  end

  subgraph Edge["接入层"]
    NG["Nginx :8080<br/>静态资源 + 反向代理 + SSE透传"]
  end

  subgraph Java["Spring Boot 后端 :8081"]
    BFF["Agent BFF<br/>鉴权 / 限流 / 委托令牌 / SSE 转发"]
    API["业务 API<br/>商铺 / 博客 / 优惠券 / 秒杀预扣"]
    TOOL["内部工具 API<br/>/internal/agent/**"]
    PROD["RocketMQ Producer<br/>三态发送 + Outbox"]
    CONS["RocketMQ Consumer<br/>订单 / 超时 / 内容同步 / 画像"]
    SVC["领域服务"]
  end

  subgraph Py["Python Agent :8090"]
    FAST["FastAPI + HMAC 鉴权"]
    LG["LangGraph 状态机"]
    RAG["混合检索 + RRF + 重排"]
    ING["索引 Worker"]
  end

  subgraph Infra["基础设施"]
    DB[("MySQL :3306")]
    REDIS[("Redis :6379")]
    RMQ[("RocketMQ :9876/:10911")]
    QD[("Qdrant :6333")]
  end

  LLM["DeepSeek API"]
  EMB["通义 Embedding / Rerank"]

  H5 --> NG
  NG --> BFF
  NG --> API
  BFF -->|"HTTP + SSE (HMAC)"| FAST
  FAST --> LG
  LG -->|"委托令牌 (RSA)"| TOOL
  LG --> RAG
  LG --> LLM
  RAG --> QD
  RAG --> EMB
  ING --> EMB
  ING --> QD
  API --> SVC
  TOOL --> SVC
  SVC --> DB
  SVC --> REDIS
  PROD --> RMQ
  RMQ --> CONS
  CONS --> SVC
  CONS -->|"HTTP 触发索引"| ING
```

### 核心设计拆解

#### 1. 秒杀异步化链路（M1 + M2）
- **改造前痛点**：Redis 扣库存、`save(order)`、MySQL 扣库存三步同步执行，无事务边界、无幂等键、超时靠每分钟扫表且无锁。
- **改造后架构**：
  - **接单层**：令牌桶限流 → 活动时间窗 → `reqmap` 复用防重点击 → `seckill.lua` 原子预扣 → 写 `tb_seckill_request` → 发送 `SECKILL_ORDER_REQUESTED`（三态处理：`SEND_OK` 返 202、`SEND_FAILED` 原子回补返 503、`SEND_UNKNOWN` 不盲补交由核查任务收敛）。
  - **落单层**：`SeckillOrderConsumer` 继承统一消费基座，在同一数据库事务中完成 `tb_message_consume_log` 幂等插入 + MySQL 库存扣减 + 唯一约束落单，提交后发送 5 分钟延迟消息 `ORDER_TIMEOUT_CHECK`。
  - **兜底与对账**：超时消费者 CAS 取消并单次回补库存；原定时扫描降级为加锁兜底；对账服务每 10 分钟比对 Redis / MySQL / 有效订单，只自动修复安全方向（如 `REDIS_LOW`），超卖类异常只告警留痕 `tb_reconcile_log`。

#### 2. Agent 状态机、混合 RAG 与写操作确认（M3 + M4 + M5 + M6）
- **信任边界**：Java BFF 校验用户 JWT 与会话归属，`/agent/chat` 仅签发 `tools:read + tools:profile` 委托令牌（绝不签发 `tools:write`）；仅在 `/agent/chat/resume` 校验 `actionId` 归属、120s 有效期与单次消费且 `approved=true` 后才签发**交易绑定（Transaction-Bound）`tools:write` 令牌**（RSA 签名锁定 `actionId`、`tool` 与目标券 ID），密码学层面保证未确认的写操作或被提示注入篡改目标的写操作不可执行。
- **LangGraph 主图**：
  ```text
  guard_input → load_context（Top 8 画像）→ route_intent
     ├─ 闲聊 / 越界 ─────────────→ answer_direct → END
     ├─ 知识问答（评价/菜品/规则）─→ retrieve_knowledge → compose（带 [n] 引用）→ END
     ├─ 写操作（领券 / 秒杀）─────→ prepare_write → confirm_write(interrupt)
     │                               ├─ approved=true  → execute_write（Idempotency-Key=actionId）→ compose → END
     │                               └─ approved=false → answer_rejected → END
     └─ 找店 / 详情 / 查券 / 查单 ─→ plan → execute_tools（画像重排 + 结构化卡片）→ grade（最多重试2次/8步/6工具/20s硬预算）→ compose → END
  ```
- **混合 RAG 索引与同步**：
  - 店铺 / 博客 / 评论聚合 / FAQ 四类规范化文档由 Java 内部批量取数接口提供；
  - 索引采用 **1024 维稠密向量（`text-embedding-v3`）+ 稀疏向量（jieba 分词 + 餐饮单字白名单 BM25）** 双路召回（各 Top 40）→ **RRF 融合 Top 20** → **`qwen3-rerank` 精排 Top 6** + 双量纲最低相关度阈值防越界编造；Qdrant 故障自动回退本地关键词索引；
  - 业务侧修改店铺/发布博客发布 `CONTENT_CHANGED` 事件，Java 消费者触发 Python 增量索引（30 秒内可见）；支持新建时间戳集合 + 校验 + Qdrant 别名原子切换的**零停机全量重建与秒级回滚**。
- **行为画像、配额限流与隐私清理（M6）**：
  - 店铺浏览 / 博客点赞 / 收藏 / 领券 / 下单异步发布 `USER_BEHAVIOR`，`BehaviorConsumer` 同事务幂等消费更新 `tb_user_preference` 并刷新商铺热度 ZSet；每日 30 天半衰期衰减、显式偏好压制弱行为冲突、Top 8 + Redis 5 分钟缓存；
  - `AgentQuotaService` 强制 20 条/分钟、200k token/日、单会话并发 1，写操作对 Redis 故障按 **fail-closed（503）** 拒绝；`AuditConsumer` 消费 `AGENT_AUDIT` 归档写操作审计（90 天保留），支持按 `traceId` 全链还原；删除会话同步清理 Python LangGraph checkpointer。

---

## 📦 仓库结构与已包含资料

本仓库完整包含**原黑马点评 Java 全部业务代码（认证、商铺、优惠券、秒杀、博客、UV/DAU 统计）**以及 **M0–M8 全部改造代码、数据库脚本、Agent 服务、压测/演练/验收脚本、真机证据与面试交付包**：

```text
.
├── src/                                  # Java Spring Boot 后端（含原业务 + M0–M8）
│   ├── main/java/com/hmdp/
│   │   ├── controller / service / mapper / entity / dto / utils   # 原黑马点评完整业务 + 改造
│   │   ├── mq/                           # M1/M6/M7: 统一信封、三态生产者、消费基座、Outbox、死信重放、五类业务消费者
│   │   ├── seckill/                      # M2/M7: 预扣、订单/超时消费者、发送核查、对账、结果查询与 SSE、性能调优
│   │   ├── internal/                     # M3/M5/M6/M7: 委托令牌、鉴权拦截、内部工具 API、RAG 取数与同步、写审计与保留任务
│   │   ├── profile/                      # M6: 五类行为事件发布、用户画像归一化/缓存/冲突排序与 30 天衰减任务
│   │   └── agent/                        # M3/M4/M6/M7: BFF 转发客户端、HMAC 签名、对话/恢复 SSE、配额限流、确认态、可观测与隐私清理
│   └── main/resources/
│       ├── db/hmdp.sql                   # 原黑马点评基础建表与初始化数据 SQL
│       ├── db/migration/V1__*.sql..V10__*.sql # M1–M7 增量版本化迁移脚本（启动自动按自然序号幂等执行）
│       └── lua/                          # 5 个 Redis Lua 原子脚本（秒杀预扣/补偿、限流、点赞、热度）
├── agent/                                # Python Agent 服务
│   ├── app/                              # FastAPI 入口、LangGraph 状态机（含 interrupt/resume）、工具注册表、RAG 管道、Redis HMAC Nonce、指标采集
│   ├── evals/                            # M5: 48 篇合成语料 + 60 题黄金评测集
│   ├── scripts/                          # RAG 评测与测试语料生成脚本
│   └── tests/                            # 202 项 pytest 单测套件（语句覆盖 80%+）
├── frontend/                             # H5 前端改造页面副本（shop-detail.html、完整 5 卡片 chat.html）与部署说明
├── infra/                                # Nginx 反代/SSE/TraceId 配置、RocketMQ broker.conf
├── config/hmdp.env.example               # 环境变量配置模板（无明文密钥）
├── docker-compose.infra.yml              # RocketMQ 5.3.1 (remoting) + Qdrant 1.12.4 一键编排
├── loadtest/                             # k6 秒杀压测脚本、重复点击脚本、M4 20 题回归题集
├── scripts/                              # 启停、初始化、M0–M8 自动化验收、演示重置/3连演练、干净环境重建校验脚本
├── start-hmdp.ps1                        # Windows 本地一键编译与依赖顺序启动脚本（含 WinNAT 端口检测）
└── docs/                                 # 全套设计文档、项目计划、M0–M8 执行报告、ADR、契约、真机证据与交付包
    ├── backend-agent-design.md           # 详细系统架构设计文档
    ├── project-plan.md                   # M0–M8 93 项任务拆解、Gate 门禁与 100% 签字进度表
    ├── contracts/                        # M7: Java ↔ Python 共享 JSON Schema 双向契约（内部 API / MQ 信封 / SSE 事件）
    ├── delivery/                         # M8 交付包：5 分钟演示剧本、架构三图与 10 分钟口述稿、44 题面试问答、重建指南、已知边界清单
    ├── M0–M8-execution-report.md         # 各里程碑执行报告与真机踩坑复盘
    ├── decisions/M0–M8-decisions.md      # 各阶段关键架构决策记录（ADR）
    └── evidence/                         # 全阶段真机压测、F1–F10 演练、3 连演示、干净库重建日志与评测报告归档
```

---

## 🛠️ 技术栈

| 层面 | 技术选型 |
| :--- | :--- |
| **Java 后端** | Java 8 目标（兼容高版本 JDK 编译）、Spring Boot `2.3.12`、MyBatis-Plus `3.4.3`、WebFlux（仅用于 BFF `WebClient`）、RocketMQ Spring `2.2.3`、Spring Actuator、JUnit 5 + Testcontainers |
| **Python Agent** | Python `3.11+`、FastAPI `0.115.6`、LangGraph `0.2.60`、LangChain-OpenAI、Qdrant Client `1.12.1`、DashScope SDK、httpx、jieba、structlog、pytest、ruff |
| **模型与检索** | DeepSeek（`deepseek-flash`，支持无 Key `LLM_MODE=mock`）、通义 `text-embedding-v3`（1024 维）& `qwen3-rerank`（原 `deepseek-chat` / `gte-rerank` 下线后已平滑迁移） |
| **存储与中间件** | MySQL、Redis、Apache RocketMQ `5.3.1`（remoting 协议 `9876/10911`）、Qdrant `1.12.4`（`6333/6334`）、Nginx |

---

## 🚀 本地快速启动（Windows）

### 1. 前置准备
- 本机安装：MySQL（导入 `src/main/resources/db/hmdp.sql`）、Redis、JDK、Maven、Python 3.11+、Docker Desktop、Nginx。
- 参考 [config/hmdp.env.example](config/hmdp.env.example) 在 `%USERPROFILE%\.hmdp\hmdp.env` 创建本地配置（或运行 `scripts/init-env.ps1`）。
  - **无 API Key 也能体验**：设置 `LLM_MODE=mock`，无需 DeepSeek / DashScope Key 即可跑通完整对话、工具调用与 RAG 链路。
  - 配置 `DEEPSEEK_API_KEY` 与 `DASHSCOPE_API_KEY` 后可切换真实大模型与真实语义检索。

### 2. 启动基础设施与服务
```powershell
# 1. 启动 RocketMQ 与 Qdrant 容器
docker compose -f docker-compose.infra.yml up -d

# 2. 生成离线依赖 classpath（首次或 pom.xml 变更后）
mvn dependency:build-classpath "-Dmdep.outputFile=target/run-classpath.txt"

# 3. 一键编译并按顺序拉起基础设施、Java (:8081) 与 Python Agent (:8090)
powershell -ExecutionPolicy Bypass -File .\start-hmdp.ps1 -Rebuild
```

### 3. 健康检查与测试
```powershell
# 健康检查
curl http://127.0.0.1:8081/actuator/health
curl http://127.0.0.1:8090/health
curl http://127.0.0.1:6333/collections

# 运行 Java 单元测试（173 项，核心覆盖 70.4%+）
mvn test

# 运行 Python 单元测试与静态检查（202 项，语句覆盖 80%+）
cd agent; ruff check app tests scripts; pytest -q

# 运行 M8 一键演示复位 / 3 连自动演练 / 干净环境重建校验
powershell -ExecutionPolicy Bypass -File .\scripts\reset-demo.ps1
powershell -ExecutionPolicy Bypass -File .\scripts\run-demo-m8.ps1 -Repeat 3
powershell -ExecutionPolicy Bypass -File .\scripts\verify-clean-rebuild.ps1

# 运行 M7 加固套件（集成 / 压测 / F1-F10 故障演练 / 安全自查 / 观测看板）
powershell -ExecutionPolicy Bypass -File .\scripts\run-m7-it.ps1
powershell -ExecutionPolicy Bypass -File .\scripts\load-m7-suite.ps1
powershell -ExecutionPolicy Bypass -File .\scripts\fault-m7-suite.ps1
powershell -ExecutionPolicy Bypass -File .\scripts\security-audit-m7.ps1
powershell -ExecutionPolicy Bypass -File .\scripts\check-observability.ps1
```

---

## 📚 推荐阅读顺序（给学习与面试准备的同学）

1. **面试/答辩速通交付包（M8）**：
   - [架构三图与 10 分钟口述稿](docs/delivery/architecture-walkthrough.md)（含 3 分钟极速版与不看文档自检卡）
   - [44 题面试问答手册与 3 轮模拟面试复盘](docs/delivery/interview-qa.md)（32 题 + 量级×10 / 换模型 / 多实例追问）
   - [5 分钟现场演示剧本与 6 类应急话术](docs/delivery/demo-script.md)
   - [干净环境重建与 12 条真机排障指南](docs/delivery/env-rebuild-guide.md)
   - [已知问题、系统边界与生产演进路线](docs/delivery/known-limitations-and-roadmap.md)
2. **全局设计**：[docs/backend-agent-design.md](docs/backend-agent-design.md) — 围绕“为什么这样设计、哪里会坏、坏了怎么办”展开。
3. **任务与门禁**：[docs/project-plan.md](docs/project-plan.md) — 查看 93 项任务的依赖图、关键路径与 Gate G0–G8 全绿签字记录。
4. **真机复盘**：阅读 `docs/M0-execution-report.md` 至 `docs/M8-execution-report.md` 以及 `docs/decisions/`，重点看真机踩坑（如令牌桶时间戳 bug、`updateById` 覆盖 `ON UPDATE`、代理劫持回环、JDK 25 注解处理、LangGraph `interrupt()` 恢复 `traceId` 漂移、Java↔Python 双向探活风暴、F3 `RemotingConnectException` 三态分类偏差与 MyBatis DEBUG 日志 PII 泄露等）与取舍权衡。

---

## 📝 更新日志（Changelog）

- **2026-12-21（M8 完成 · G8 通过 · 全项目 93/93 收官）**：完成 M8-01 ~ M8-05 全部交付材料与真机验收：新增 `scripts/reset-demo.ps1`、`scripts/run-demo-m8.ps1`、`scripts/verify-clean-rebuild.ps1` 与 `docs/delivery/` 五份交付文档（5 分钟演示剧本与应急预案、三张核心架构图与 10 分钟/3 分钟口述稿、44 题面试问答与 3 轮模拟面试记录、7 步干净环境重建与 12 条排障手册、诚实已知问题与 P0/P1/P2 演进路线）；真机真实 DeepSeek（`llmMode=real`）+ RocketMQ + Qdrant 连续 3 轮演示 **30/30 PASS（0 翻车）**，独立空库 `hmdp_clean_verify` 重建校验 **15/15 PASS**，Java **155** / Python **115** 单测全绿。
- **2026-12-20（M7 完成 · G7 通过）**：完成 M7-01 ~ M7-08 全部加固与真机验证：Java **155** 单测（JaCoCo 0.8.14 核心模块行覆盖 **70.4%**）、Python **115** 单测（覆盖 **80%**）；一键集成测试 `run-m7-it.ps1` **4/4 PASS**（含真机 RocketMQ `MqReliabilityIT` 5/5）；共享 JSON Schema 双向契约 **6/6**；秒杀/SSE/RAG 压测零失败（秒杀吞吐翻倍至 872–1,087 req/s、RAG 50 QPS P95 降至 **242.5ms**、100 并发 SSE 100/100 无截断）；**F1–F10 故障演练 10/10 PASS**；安全自查 0 FAIL + Redis HMAC nonce 多实例防重放 + 根治 MyBatis PII 日志 + 统一可观测与告警看板验证。
- **2026-12-16（M6 完成 · G6 & G1-B 通过）**：完成 M6-01 ~ M6-11 与 M1 G1-B 收尾（行为画像 `BehaviorConsumer` 与 30 天衰减、领券/秒杀写工具、LangGraph `interrupt()` + `/agent/chat/resume` 双重确认防线、配额限流与写操作 fail-closed、`AuditConsumer` 与 90 天写审计、完整 5 卡片聊天页与隐私清理）；真机 `verify-m6.ps1`（真实 DeepSeek + RocketMQ）**27/27 PASS**，Java **138** / Python **96** 单测全过。
- **2026-12-16**：上线 GitHub 仓库首页说明与实时进度看板，归档 M0–M5 全量源码、文档与证据。
- **2026-12-09（M5 完成 · `c330b3d`）**：完成 RAG 混合检索（Qdrant dense+sparse RRF + 重排 + `[n]` 引用）、`CONTENT_CHANGED` 30s 增量同步、零停机别名重建/回滚与 60 题评测集；真机 `verify-m5.ps1` 28/28 PASS，G5 链路门禁通过。
- **2026-11-24（M4 完成 · `bbefcf7`）**：完成 Python Agent 服务、LangGraph 状态机、Mock/DeepSeek 双模式、3 个只读工具、Java BFF SSE 与最小聊天页；20 题回归 20/20，G4 通过。
- **2026-11-23（M1–M3 完成 · `25959ae`）**：完成 RocketMQ 消息基座与可靠性 IT（5/5）、秒杀异步化改造与 2,000 并发压测验证（G2）、委托令牌信任边界与内部工具 API（G3 31/31 PASS）。
- **2026-11-11（M0 完成 · `42d81d5`）**：完成工程基线、Docker Compose 基础设施、配置/密钥外部化与全链路 `traceId`（G0 11/11 PASS）。
- **Baseline（`23c96da` / `4379075`）**：原黑马点评（城觅）Java 业务基线与五大能力完善。

> 🎉 **项目里程碑 M0–M8 已全部交付通关（93 / 93 · 100%）** — 如需进一步向生产演进，请参考 [已知问题与演进路线](docs/delivery/known-limitations-and-roadmap.md)。
