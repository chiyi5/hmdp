# hmdp

在经典本地生活单体系统（Spring Boot + MySQL + Redis）基础上，完成两大工程级演进：

1. **高并发秒杀与消息可靠性改造**：引入 **RocketMQ**，将秒杀从同步写重构为 **「Redis Lua 原子预扣 + 消息削峰排队 + 消费者同事务幂等落单」**，补齐三态发送处理、延迟超时取消、发送核查与迟到消息行锁互斥、三方自动安全对账、Outbox 本地消息表（锁续租 + 指数退避）以及死信查询重放。
2. **企业级信任边界的 AI Agent & 混合 RAG**：新增独立 **Python（FastAPI + LangGraph）Agent 服务**，以 Java 为唯一业务与信任边界（BFF + 短期独立 RSA 委托令牌 + 写操作交易绑定 + 内网 HMAC/Redis Nonce 防重放 + 全链审计），编排工具调用与 **Qdrant 稠密 + 稀疏（BM25）RRF 混合检索 + 重排 + `[n]` 可追溯引用**，对外提供 C 端探店助手。

---

## 核心工程能力

| 模块 | 核心设计与实现 |
| :--- | :--- |
| **高并发与一致性（Java + RocketMQ）** | 令牌桶限流、Redis Lua 原子预扣/防幽灵库存补偿、库存与去重 Set 联动自愈、发送三态（`SEND_OK`/`SEND_FAILED`/`SEND_UNKNOWN`）精确分类、`tb_message_consume_log` 同事务幂等消费、Outbox 本地消息表（分布式锁续租 + 指数退避）、5 分钟延迟取消 + 兜底扫描、三方保守对账、死信队列查询重放、全链路 `X-Trace-Id` |
| **AI Agent 与混合 RAG（Python + LangGraph + Qdrant）** | LangGraph 显式状态机（输入防护 / 偏好加载 / 多轮追问改写 / 意图路由 / 规划与并行工具调用 / 反思重试 / 写操作 `interrupt()` 人工确认 / 步数·耗时·Token 硬预算熔断）、支持 `MemorySaver` 与标准 Redis Checkpointer（多实例共享图状态与跨 Worker 确认恢复）、DeepSeek 真实与 Mock 双模式、Qdrant 1024 维稠密（`text-embedding-v3`）+ 稀疏（jieba + 餐饮单字白名单 BM25）RRF 混合检索 + `qwen3-rerank` 精排 + 双量纲拒答阈值 + `[n]` 引用、30s 内容变更增量同步与零停机别名重建/回滚 |
| **跨栈信任边界与安全** | Python 仅监听回环内网、不直连 MySQL/Redis/MQ；Java BFF 签发独立 RSA 委托令牌（`/agent/chat` 仅授 `tools:read + tools:profile`，`/agent/chat/resume` 一次性核销 `actionId` 后才签发绑定 `(act, wtool, wtgt)` 的交易级 `tools:write` 令牌）；内网 HMAC 时间窗 + Redis Nonce 防重放；`Idempotency-Key` 幂等；用户配额限流与写操作 fail-closed；90 天写审计与隐私一键清理 |

---

## 总体架构

**架构分工**：Java 管业务事实与信任边界，Python 管语义理解与图编排，RocketMQ 管异步削峰与最终一致，Qdrant 管稠密与稀疏混合检索。

```mermaid
flowchart LR
  subgraph Client["客户端"]
    H5["移动端 H5 / 探店聊天页"]
  end

  subgraph Edge["接入层"]
    NG["Nginx :8080<br/>静态资源 + 反向代理 + SSE 透传"]
  end

  subgraph Java["Spring Boot 后端 :8081"]
    BFF["Agent BFF<br/>鉴权 / 配额 / 委托令牌 / SSE 转发"]
    API["业务 API<br/>商铺 / 博客 / 优惠券 / 秒杀预扣"]
    TOOL["内部工具 API<br/>/internal/agent/**"]
    PROD["RocketMQ Producer<br/>三态发送 + Outbox"]
    CONS["RocketMQ Consumer<br/>订单 / 超时 / 内容同步 / 画像 / 审计"]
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
  LG -->|"RSA 委托令牌"| TOOL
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

### 核心链路拆解

#### 1. 秒杀异步化与一致性闭环
- **接单层**：IP 令牌桶限流 → 活动时间窗（5s 本地短缓存）→ Redis `reqmap` 复用防连点 → `seckill.lua` 原子预扣（缺失时回源重建库存与已购去重 Set）→ 落事实表 `tb_seckill_request` → Pipeline 写缓存 → 500ms 同步发 `SECKILL_ORDER_REQUESTED`（`SEND_OK` 返 202、`SEND_FAILED` 原子回补返 503、`SEND_UNKNOWN` 不盲补交由核查任务收敛）。
- **落单层**：`SeckillOrderConsumer` 继承统一消费基座，在同一数据库事务内完成 `tb_message_consume_log` 幂等插入 → `SELECT ... FOR UPDATE` 锁请求行防迟到消息竞态 → MySQL `stock > 0` 扣减 → 唯一索引落单；提交后发送 5 分钟延迟消息 `ORDER_TIMEOUT_CHECK` 与行为事件。
- **兜底与对账**：超时消费者 CAS 取消未支付订单并单次回补库存；定时扫描降级为加锁兜底；`SeckillReconcileService` 每 10 分钟比对 Redis / MySQL / 有效订单，仅自动修复安全方向（`REDIS_LOW` 且无在途请求），超卖类异常只告警留痕 `tb_reconcile_log`。

#### 2. LangGraph 状态机、混合 RAG 与写操作确认
- **状态机主图**：
  ```text
  guard_input → load_context（Top 8 画像）→ resolve_followup → route_intent
     ├─ 闲聊 / 越界 ─────────────→ answer_direct → END
     ├─ 知识问答（评价/菜品/规则）─→ retrieve_knowledge → compose（带 [n] 引用）→ END
     ├─ 写操作（领券 / 秒杀）─────→ prepare_write → confirm_write(interrupt)
     │                               ├─ approved=true  → execute_write（Idempotency-Key=actionId）→ compose → END
     │                               └─ approved=false → answer_rejected → END
     └─ 找店 / 详情 / 查券 / 查单 ─→ plan_tools → execute_tools（画像重排 + 卡片）→ grade（最多重试2次/硬预算）→ compose → END
  ```
- **信任边界**：`/agent/chat` 绝不签发写权限；用户确认卡片后，`/agent/chat/resume` 在 Redis 校验 `actionId` 归属、120s 有效期与单次消费，仅在 `approved=true` 时签发绑定 `(actionId, tool, targetId)` 的短期 RSA `tools:write` 令牌，内部写接口强校验三者匹配，防止越权换工具或换券。
- **混合 RAG 与增量同步**：店铺/博客/评论聚合/FAQ 四类文档采用 1024 维稠密 + jieba BM25 稀疏双路召回（各 Top 40）→ RRF Top 20 → `qwen3-rerank` Top 6 + 双量纲拒答阈值；Qdrant 异常自动降级本地关键词索引；业务内容变更通过 `CONTENT_CHANGED` 30 秒内增量入库，支持时间戳新集合 + 别名原子切换的零停机全量重建与回滚。
- **行为画像、配额与隐私**：五类用户行为异步写入 `USER_BEHAVIOR`，`BehaviorConsumer` 同事务幂等更新 `tb_user_preference` 并刷新热度 ZSet，支持 30 天半衰期衰减与显式偏好优先；`AgentQuotaService` 限制 20 条/分钟、200k token/日、单会话并发 1（写操作 fail-closed）；支持一键清空偏好与删除会话（同步清理 Python checkpointer）。

---

## 实测验证与质量基线

| 验证维度 | 实测结果 | 证据与脚本 |
| :--- | :--- | :--- |
| **单元测试与静态检查** | Java **173** 项单测全绿（核心覆盖 70.4%+）；Python **210** 项 `pytest` 全绿（覆盖 80%+，含跨实例 Redis `interrupt/resume` 恢复）且 `ruff` 0 报错；Java ↔ Python 共享 JSON Schema 双向契约 **6/6 PASS** | `mvn test` · `pytest` · `ruff` · [contracts/](docs/contracts/) |
| **真实模型 RAG / 路由 / 生成评测** | 真实 `text-embedding-v3` + `qwen3-rerank` 72 题评测：**Recall@5 = 1.0、Coverage@5 = 1.0、MRR = 0.9444、nDCG@10 = 0.9567、引用准确率 = 1.0、越界拒答率 = 1.0**（P50 = 249.2ms / P95 = 450.9ms）；`deepseek-flash` 留出集路由 **28/28**、追问改写 **10/10**；回答评测未提及细节拒答 **17/17**、冲突陷阱 **7/7** | [my-eval-real-v3.json](docs/evidence/my-eval-real-v3.json) · [routing-holdout-v2.json](docs/evidence/routing-holdout-v2.json) · [my-eval-answers-v2.json](docs/evidence/my-eval-answers-v2.json) |
| **高并发压测** | 秒杀 2,000 并发 **100/100 落单零超卖**、三方一致，吞吐 872–1,087 req/s；SSE 100 并发 **100/100 无截断**；RAG 50 QPS **P95 = 242.5ms** | [m2-summary.md](docs/evidence/m2-summary.md) · [m7-summary.md](docs/evidence/m7-summary.md) |
| **故障注入与可靠性** | **F1–F10 故障演练 10/10 PASS**（重复投递、消费者宕机、Broker 停服/挂起、Redis 清空、Qdrant/Rerank 故障、LLM 超时、越权矩阵）；`MqReliabilityIT` **5/5 PASS** | [fault-m7-suite.ps1](scripts/fault-m7-suite.ps1) · [run-m7-it.ps1](scripts/run-m7-it.ps1) |
| **端到端与干净环境校验** | 真实 DeepSeek 连续 3 轮端到端演示 **30/30 PASS**；独立空库 `hmdp.sql` → `V1`–`V10` 重建校验 **15/15 PASS**；安全自查 **0 FAIL** | [m8-summary.md](docs/evidence/m8-summary.md) · [security-audit-m7.ps1](scripts/security-audit-m7.ps1) |

> **指标口径说明**：
> - M4 20 题回归首字 P95（492ms）口径为首个 `delta` 片段（含基于工具结果的确定性开场）；纯大模型首 token（TTFT）受公网与模型端影响，实测在 1.0–3.8s 波动。
> - RAG 评测严格区分两套口径：离线管道基线（`embedding=mock` + 真实 Qdrant，Recall@5 = 0.9792 / P95 = 15.28ms）用于无 Key CI 回归；真实语义基线（`text-embedding-v3` + `qwen3-rerank`，阈值标定 `minRelevance=0.5`，Recall@5 = 1.0 / MRR = 0.9444 / P95 = 450.9ms）见 `docs/evidence/my-eval-real-v3.json`。店内未提及细节题（如“是否有儿童座椅”）在检索层仅拦截 2/12，由生成层 Prompt 约束实现二道防线 17/17 诚实拒答。

---

## 仓库结构

```text
.
├── src/                                      # Java Spring Boot 后端
│   ├── main/java/com/hmdp/
│   │   ├── controller / service / mapper / entity / dto / utils  # 基础业务（认证、商铺、券、博客、统计）
│   │   ├── mq/                               # 统一信封、三态生产者、消费基座、Outbox、死信重放、五类消费者
│   │   ├── seckill/                          # 预扣、取消、发送核查、库存自愈、三方对账、结果查询与 SSE
│   │   ├── internal/                         # RSA 委托令牌（含交易绑定）、内部工具 API、RAG 取数同步、写审计
│   │   ├── profile/                          # 行为事件发布、用户画像缓存/冲突排序与 30 天衰减
│   │   └── agent/                            # BFF 转发、HMAC 签名、对话/恢复 SSE、配额限流、确认态、隐私清理
│   └── main/resources/
│       ├── db/hmdp.sql                       # 基础建表与初始化数据
│       ├── db/migration/V1__*.sql..V10__*.sql # 版本化增量迁移脚本（启动自动按自然序号幂等执行）
│       └── lua/                              # 6 个 Redis Lua 原子脚本（预扣/补偿/对账/限流/点赞/热度）
├── agent/                                    # Python Agent 服务（FastAPI + LangGraph）
│   ├── app/                                  # API、状态机、工具注册表、混合 RAG 管道、HMAC Nonce、指标采集
│   ├── evals/                                # 48 篇合成语料 + 60 题评测集 + 路由评测集
│   ├── scripts/                              # RAG / 路由 / 回答评测脚本
│   └── tests/                                # 210 项 pytest 单测套件
├── frontend/                                 # H5 前端改造页面（shop-detail.html、chat.html）与演示 Nginx 配置
├── infra/                                    # RocketMQ broker.conf 与 Nginx 网关参考配置片段
├── config/hmdp.env.example                   # 环境变量模板（无明文密钥）
├── docker-compose.infra.yml                  # RocketMQ 5.3.1 (remoting) + Qdrant 1.12.4 一键编排
├── loadtest/                                 # k6 秒杀压测脚本、重复点击脚本与回归题集
├── scripts/                                  # 启停、初始化、集成测试、压测、故障注入、安全审计与重置脚本
├── start-hmdp.ps1                            # Windows 本地一键编译与启动脚本
└── docs/                                     # 架构设计、ADR 决策记录、JSON Schema 契约、压测证据与边界说明
```

---

## 技术栈

| 层面 | 技术选型 |
| :--- | :--- |
| **Java 后端** | Java 8 目标（兼容高版本 JDK 编译）、Spring Boot `2.3.12`、MyBatis-Plus `3.4.3`、WebFlux（仅用于 BFF `WebClient`）、RocketMQ Spring `2.2.3`、Spring Actuator、JUnit 5 + Testcontainers |
| **Python Agent** | Python `3.11+`、FastAPI `0.115.6`、LangGraph `0.2.60`、LangChain-OpenAI、Qdrant Client `1.12.1`、DashScope SDK、httpx、jieba、structlog、pytest、ruff |
| **模型与检索** | DeepSeek（`deepseek-flash`，支持无 Key `LLM_MODE=mock`）、通义 `text-embedding-v3`（1024 维）& `qwen3-rerank` |
| **存储与中间件** | MySQL、Redis、Apache RocketMQ `5.3.1`（remoting `9876/10911`）、Qdrant `1.12.4`（`6333/6334`）、Nginx |

---

## 本地快速启动（Windows）

### 1. 环境与配置准备
- 安装 MySQL（建库 `hmpd` 并导入 `src/main/resources/db/hmdp.sql`）、Redis、JDK、Maven、Python 3.11+、Docker Desktop。
- 参考 [config/hmdp.env.example](config/hmdp.env.example) 在 `%USERPROFILE%\.hmdp\hmdp.env` 配置本地环境变量（或运行 `scripts/init-env.ps1`）：
  - **离线体验**：设置 `LLM_MODE=mock`，无需 API Key 即可跑通完整对话、工具调用与 RAG 链路；
  - **完整体验**：填入 `DEEPSEEK_API_KEY` 与 `DASHSCOPE_API_KEY` 后切至真实模型与语义检索。

### 2. 启动基础设施与后端服务
```powershell
# 1. 启动 RocketMQ 与 Qdrant 容器
docker compose -f docker-compose.infra.yml up -d

# 2. 启动 Java (:8081) 与 Python Agent (:8090)
powershell -ExecutionPolicy Bypass -File .\start-hmdp.ps1 -Rebuild
```
> 若中间件部署在独立 Linux 虚拟机，可使用 [scripts/local/start-vm-infra.sh](scripts/local/start-vm-infra.sh) 与 [scripts/local/start-local.ps1](scripts/local/start-local.ps1)。前端部署与 Nginx 启动方式见 [frontend/README.md](frontend/README.md)。

### 3. 健康检查与测试
```powershell
# 健康检查
curl http://127.0.0.1:8081/actuator/health
curl http://127.0.0.1:8090/health
curl http://127.0.0.1:6333/collections

# Java 单元测试（173 项）
mvn test

# Python 静态检查与单元测试（210 项）
cd agent; ruff check app tests scripts; pytest -q

# 集成测试 / 压测 / 故障演练 / 安全自查 / 可观测检查
powershell -ExecutionPolicy Bypass -File .\scripts\run-m7-it.ps1
powershell -ExecutionPolicy Bypass -File .\scripts\load-m7-suite.ps1
powershell -ExecutionPolicy Bypass -File .\scripts\fault-m7-suite.ps1
powershell -ExecutionPolicy Bypass -File .\scripts\security-audit-m7.ps1
powershell -ExecutionPolicy Bypass -File .\scripts\check-observability.ps1
```

---

## 设计文档与工程记录

- **系统架构设计**：[docs/backend-agent-design.md](docs/backend-agent-design.md) — 业务边界、一致性方案、故障模式与取舍分析
- **核心架构图与链路拆解**：[docs/delivery/architecture-walkthrough.md](docs/delivery/architecture-walkthrough.md)
- **关键架构决策记录（ADR）**：[docs/decisions/](docs/decisions/) — M0–M8 各阶段技术选型与权衡记录
- **跨服务双向契约**：[docs/contracts/](docs/contracts/) — 内部工具 API、MQ 信封与 SSE 事件 JSON Schema
- **干净环境重建与排障**：[docs/delivery/env-rebuild-guide.md](docs/delivery/env-rebuild-guide.md)
- **已知限制与生产演进路线**：[docs/delivery/known-limitations-and-roadmap.md](docs/delivery/known-limitations-and-roadmap.md)
- **实测报告与演练证据**：[docs/evidence/](docs/evidence/)
