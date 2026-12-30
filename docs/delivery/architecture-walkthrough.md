# M8-02 城觅（hm-dianping）架构讲解稿与三张核心图

> 对应计划：`docs/project-plan.md` §10（M8-02）
> 组织主线：**边界 → 一致性 → 降级**（附三张可直接画在白板上的图、10 分钟口述全稿、3 分钟快讲版与不看文档自检卡）

---

## 一、三张核心架构图（严格对齐 M0–M7 落地实现）

### 图 1：总体架构与三条信任边界

```mermaid
flowchart LR
  subgraph Client["客户端"]
    H5["移动端 H5 / 探店聊天页 (chat.html / shop-detail.html)"]
  end

  subgraph Edge["接入层 Nginx :8080"]
    NG["静态资源 + /api 反代 + X-Trace-Id 透传 + SSE 关闭缓冲"]
  end

  subgraph Java["边界 1：Java Spring Boot :8081 (唯一业务与信任边界)"]
    BFF["Agent BFF (/agent/chat /resume /sessions /preferences)\nJWT 校验 / 20次每分限流 / 200k日配额 / 确认态管理"]
    API["业务 API (/shop /blog /voucher /voucher-order)"]
    TOOL["内部工具 API (/internal/agent/**)\n委托令牌验签 / Scope 隔离 / 幂等 / 审计"]
    PROD["MessageProducer (三态发送 OK/FAILED/UNKNOWN + Outbox)"]
    CONS["5 类 MQ 消费者\n订单 / 超时 / 内容同步 / 画像 / 审计"]
    SVC["领域服务 + 定时核查/对账/衰减/保留任务"]
  end

  subgraph Py["边界 2：Python Agent :8090 (仅内网监听，无 DB/MQ 凭证)"]
    FAST["FastAPI + HMAC 防重放 (Redis Nonce)"]
    LG["LangGraph 显式状态机 (interrupt/resume + 硬预算)"]
    RAG["混合检索 (Dense+BM25 RRF + 重排 + 关键词回落)"]
    ING["索引 Worker (增量同步 + 零停机别名重建)"]
  end

  subgraph Infra["边界 3：存储与异步基础设施"]
    DB[("MySQL 8.0 :3306\n业务表 + 幂等/Outbox/审计/画像")]
    REDIS[("Redis :6379\n库存/Lua/缓存/限流/确认态/Nonce")]
    RMQ[("RocketMQ 5.3.1 :9876/:10911\n异步削峰 + 延迟取消 + DLQ")]
    QD[("Qdrant 1.12.4 :6333\n1024维稠密 + BM25稀疏 + 别名")]
  end

  LLM["DeepSeek API (支持 Mock 双模式)"]
  EMB["通义 text-embedding-v3 / gte-rerank"]

  H5 --> NG
  NG --> BFF
  NG --> API
  BFF -->|"内网 HTTP+SSE (HMAC + 委托令牌)"| FAST
  FAST --> LG
  LG -->|"RSA 短期委托令牌 (300s)"| TOOL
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
  CONS -->|"HTTP (HMAC + rag:sync) 触发索引"| ING
```

---

### 图 2：秒杀异步化、三态发送、延迟取消与安全对账全时序

```mermaid
sequenceDiagram
  autonumber
  participant U as 用户 / H5 前端
  participant J as Java 接单层 (VoucherOrderService)
  participant R as Redis (Lua + Pipeline)
  participant MQ as RocketMQ 5.3.1
  participant C as SeckillOrderConsumer
  participant T as OrderTimeoutConsumer / 核查 / 对账
  participant DB as MySQL 8.0

  U->>J: POST /voucher-order/seckill/{id}
  J->>R: 1. 令牌桶限流 Lua (seckill:rate:{ip})
  J->>J: 2. 校验活动时间窗 (5s 本地缓存)
  J->>R: 3. 查 seckill:reqmap:{uid}:{vid} (重复点击直接返回原 requestId)
  J->>R: 4. 执行 seckill.lua (原子扣库存 + SADD 一人一单)
  alt 库存未初始化 (-1) / 不足 (-2) / 重复 (-3)
    R-->>J: 返回负码 (-1 时自愈重建后重试)
    J-->>U: 200 业务拒绝或返回已有 requestId
  else 预扣成功
    J->>DB: 写入 tb_seckill_request (status=QUEUED)
    J->>R: Pipeline 合并写入 seckill:request + reqmap
    J->>MQ: syncSend(SECKILL_ORDER_REQUESTED, 500ms)
    alt SEND_OK
      J-->>U: 202 {requestId, status: QUEUED}
    else SEND_FAILED (连接拒绝 / Broker 拒收，确定未入队)
      J->>R: 原子补偿 Lua (INCR 库存 + SREM 用户 + 删 reqmap)
      J-->>U: 503 系统繁忙，请稍后重试
    else SEND_UNKNOWN (发送超时 / 刷盘超时，可能已入队)
      J->>R: 标记 SENDING_UNKNOWN (严禁立即回补，防超卖)
      J-->>U: 202 {requestId, status: SENDING_UNKNOWN}
      Note over T,DB: SeckillSendCheckTask 10s 后核查 DB 订单，无单再安全回补并置 FAILED
    end
  end

  MQ->>C: 投递 SECKILL_ORDER_REQUESTED
  C->>DB: 同一事务：INSERT tb_message_consume_log + UPDATE stock-1 WHERE stock>0 + INSERT 订单
  alt 落单成功 (事务提交后 afterCommit)
    C->>R: 回写 seckill:request status=CREATED, orderId
    C->>MQ: 发送 5 分钟延迟消息 ORDER_TIMEOUT_CHECK
  else 异常重试耗尽 (16次)
    C->>MQ: 进入 %DLQ%hmdp-order-consumer
    C->>R: 置 FAILED + 抢占 seckill:compensated 幂等回补
  end

  U->>J: GET /voucher-order/result/{requestId} (前端 500ms 轮询)
  J->>R: 读 seckill:request (Redis 丢失自动回源 MySQL 并回填)
  J-->>U: {status: CREATED, orderId}

  MQ->>T: 5 分钟后投递 ORDER_TIMEOUT_CHECK (另有 5min 加锁兜底扫描)
  T->>DB: CAS UPDATE tb_voucher_order SET status=4 WHERE id=? AND status=1
  alt CAS 影响行数 = 1
    T->>DB: UPDATE stock = stock + 1
    T->>R: 抢占补偿守卫 + 原子回补 Lua + 置 CANCELLED
  else 已支付 / 已被取消
    T-->>MQ: 直接 ACK，不重复补偿
  end

  Note over T,DB: ReconciliationService 每 10 分钟抢锁核对三方库存：仅 REDIS_LOW 自动修复，超卖/REDIS_HIGH 告警留痕
```

---

### 图 3：Agent LangGraph 显式状态机与写操作双重防线

```mermaid
stateDiagram-v2
  [*] --> guard_input: POST /agent/chat (BFF 仅签发 tools:read + tools:profile)
  guard_input --> answer_direct: 超长 / 命中提示注入 (OUT_OF_SCOPE)
  guard_input --> load_context: 放行

  load_context --> route_intent: 加载 Top 8 偏好标签 (5min Redis 缓存，无 PII)

  route_intent --> answer_direct: CHITCHAT / OUT_OF_SCOPE
  route_intent --> retrieve_knowledge: KNOWLEDGE (招牌菜/评价/券规则)
  route_intent --> plan: RECOMMEND / SEARCH / DETAIL / COUPON / ORDER_RESULT
  route_intent --> prepare_write: 写意图 (claim_voucher / seckill_voucher)

  state "只读工具反思循环 (硬预算：8步 / 6工具 / 4 LLM / 20s)" as ReadLoop {
    plan --> execute_tools: 白名单 + Pydantic Schema + 并行执行 + 4KB裁剪
    execute_tools --> grade: 画像加权排序 + 输出结构化 card
    grade --> plan: 结果为空且重试 < 2 次
  }
  grade --> compose: 结果充分或预算用尽

  state "混合 RAG 管道 (2.5s 超时)" as RagPipe {
    retrieve_knowledge: Dense Top40 + BM25 Sparse Top40\nRRF Top20 -> gte-rerank Top6\nQdrant 故障自动切 keyword-fallback\n低相关度阈值拦截越界编造
  }
  retrieve_knowledge --> compose: 推送 sources 事件 + 编号上下文

  state "写操作双重防线 (LangGraph interrupt + Scope 隔离)" as WriteGuard {
    prepare_write --> confirm_write: 查券构造摘要与 actionId (120s TTL)
    confirm_write --> [*]: interrupt() 挂起图状态，推送 need_confirm 结束首轮 SSE
    confirm_write --> execute_write: POST /agent/chat/resume (approved=true)\nBFF 校验归属/403/409/410 后才签发 tools:write
    confirm_write --> answer_rejected: approved=false (仅签发 tools:read，审计记录 approved=0)
    execute_write: 携带 Idempotency-Key=actionId 调用 Java 写接口\n不重试，输出 voucher_result / order_status 卡片
  }

  execute_write --> compose: 严格以 Java 返回结果生成说明
  answer_rejected --> [*]
  compose --> [*]: 流式 delta + PII 掩码 + 长度截断 + done
  answer_direct --> [*]
```

---

## 二、10 分钟口述讲解稿（按“边界 → 一致性 → 降级 → 取舍”组织）

> **讲解节奏**：总览 1 分钟 → 三条边界 2.5 分钟 → 一致性设计 2.5 分钟 → 降级与真机验证 2.5 分钟 → 三个核心取舍与演进 1.5 分钟。

### 第 1 段：开场与一句话架构（0:00 – 1:00）

“这个项目是在经典单体项目‘黑马点评（城觅）’上做的两层工程化改造：
1. **后端高并发一致性改造**：引入 RocketMQ，把原本‘Redis 扣减 → 同步插单 → MySQL 扣库存’三步无事务边界的秒杀，重构成 **‘Redis Lua 原子预扣 + MQ 异步削峰 + 消费者同事务幂等落单 + 延迟取消 + 安全对账’**；
2. **企业级边界的 AI Agent & RAG 改造**：新增独立的 Python（FastAPI + LangGraph）Agent 服务，接入 Qdrant 稠密 + 稀疏混合检索和 DeepSeek，提供 C 端探店助手，不仅能推荐店铺、带引用回答评价，还能在人工确认后安全地完成领券和秒杀。

整个系统不需要堆名词，核心就一句话、三条边界：
**Java 守住业务与信任边界，Python 守住理解与编排边界，RocketMQ 守住异步削峰与最终一致边界。**”

---

### 第 2 段：讲清三条边界（1:00 – 3:30）

#### 边界一：Java 是唯一的业务与信任边界（Python 绝不直连 DB/Redis/MQ）
“我们刻意没有让前端直连 Python，也没有让 Python 拿 MySQL 或 RocketMQ 的凭证：
- 前端请求先到 Java BFF，Java 统一做用户 JWT 校验、会话归属校验、用户级配额限流（20 条/分钟、20 万 token/天、单会话并发 1），再通过带时间窗和 Redis Nonce 防重放的 HMAC 签名转发给仅监听内网的 Python；
- Python 查店铺、查券、领券、秒杀只能调用 Java 的 `/internal/agent/**` 内部工具 API，携带一张由独立 RSA 密钥对签发的 **5 分钟短期委托令牌**（含 `iss`/`aud`/`sub`/`sid`/`scope`/`jti`）。
- 最关键的是 **写操作双重防线**：普通对话 `/agent/chat` 时，Java **只签发 `tools:read + tools:profile`，绝不签发 `tools:write`**。当用户说‘帮我领券’或‘帮我秒杀’，Python 在 `confirm_write` 节点用 LangGraph 的 `interrupt()` 挂起图状态，推送带 120 秒倒计时的确认卡片。只有用户在前端点击确认、调 `/agent/chat/resume`、Java 校验 `actionId` 属于该用户与该会话、未过期（410）且未被消费（409）后，Java 才在 `approved=true` 时签发 `tools:write`。哪怕大模型被提示注入完全攻破，密码学层面也绝不可能绕过确认直接写库；`userId` 也永远只从委托令牌 `sub` 取，绝不信模型入参。”

#### 边界二：Python 守住理解、编排与 RAG 边界（显式状态机 + 外部硬预算）
“为什么用 LangGraph 而不是传统 ReAct 循环？因为 ReAct 把循环控制藏在 Prompt 里，很难防死循环和失控调用。我们把流程做成显式节点：
- `guard_input` 先拦截超长输入和中英文提示注入；
- `load_context` 只加载 Top 8 偏好标签（5 分钟 Redis 缓存，不传原始对话和手机号等 PII）；
- `route_intent` 把流量分到直答、RAG 知识问答、只读工具反思循环、写操作确认四条路径；
- 整个图受外部硬预算兜底：**最多 8 步、6 次工具调用、4 次 LLM 调用、20 秒墙钟超时**，工具结果强制 Top 5 且 4KB 裁剪；
- RAG 侧采用 **Qdrant 1024 维稠密向量 + jieba BM25 稀疏向量**双路各 Top 40 召回 → **RRF 融合 Top 20** → `qwen3-rerank` 精排 Top 6，用标定后的最低相关度阈值（`0.5`）配合生成层接地约束做双层拒答，每条事实都带 `[n]` 可追溯引用。索引同步也不是让 Python 直连 RocketMQ，而是 Java 消费 `CONTENT_CHANGED` 事件后通过 HTTP 触发 Python 增量索引（30 秒内可见），并支持‘建时间戳新集合 → 校验点数 → Qdrant 别名原子切换’的零停机重建与秒级回滚。”

#### 边界三：RocketMQ 守住异步削峰与事件分级边界
“我们规划了 5 类统一信封（ULID `eventId` + `version` + `traceId`）的业务事件，但**刻意没有对所有消息做一刀切的可靠性**：
- **核心交易类**（秒杀下单、订单超时）：强可靠，同步发送三态处理 + 消费幂等表同事务 + 延迟取消 + 对账兜底；
- **数据同步类**（内容变更 `CONTENT_CHANGED`）：本地消息表 Outbox（指数退避 + 分布式锁续租）保证 DB 改完后消息最终发出；
- **画像与审计类**（用户浏览/点赞/收藏行为 `USER_BEHAVIOR`、工具审计 `AGENT_AUDIT`）：异步发送，允许极少量丢失，零主流程耗时损耗。不同业务对可靠性的成本收益不同，区分等级才是工程设计。”

---

### 第 3 段：讲清一致性设计（3:30 – 6:00）

“秒杀最容易被追问‘不超卖、不重复、不丢单、不双补’，我们是按四段链路拆解的：
1. **接单三态处理（重点亮点）**：
   预扣阶段走令牌桶限流 → 5 秒本地时间窗缓存 → `reqmap` 查重 → `seckill.lua` 原子扣库存和一人一单 → Pipeline 写入请求缓存 → 500ms `syncSend` 发 MQ。
   发送结果严格分三态：
   - `SEND_OK`：返回 HTTP 202 + `requestId`；
   - `SEND_FAILED`（连接拒绝或 Broker 明确拒收，确定未入队）：立刻执行原子补偿 Lua（`INCR` 库存 + `SREM` 用户 + 删 `reqmap`）并返回 503；
   - `SEND_UNKNOWN`（网络或刷盘超时，消息可能已入队）：**严禁立刻回补**（否则会超卖），而是标记 `SENDING_UNKNOWN` 并返 202，由 `SeckillSendCheckTask` 在 10 秒后反查 MySQL 订单，有单转 `CREATED`，无单再安全回补并置 `FAILED`。
2. **三层防重与防超卖**：
   - 请求层：`seckill:reqmap:{userId}:{voucherId}` 合并重复点击，连点 10 次返回同一个 `requestId`；
   - 消费层：`tb_message_consume_log(event_id, consumer_group)` 唯一键，**与业务写放在同一个数据库事务里**——业务回滚日志一起回滚，保证处理效果恰好一次；
   - 数据层：先执行 `UPDATE tb_seckill_voucher SET stock = stock - 1 WHERE stock > 0`，再插订单并由生成列 `active_flag`（仅未付/已付/核销为 1，取消为 NULL）+ 唯一索引 `uk_active_user_voucher` 兜底——既防止一人多单，又允许超时取消后重新参与抢购。
3. **超时取消与防双补**：
   订单提交后 `afterCommit` 发 5 分钟延迟消息 `ORDER_TIMEOUT_CHECK`，同时保留原定时扫描作为加分布式锁的兜底。两条路径共用同一个 `cancelOrder`，以 `UPDATE status=4 WHERE id=? AND status=1` 的 **CAS** 为唯一闸门，Redis 回补前还抢占 `seckill:compensated:{scope}` 幂等键，保证绝不双补库存。
4. **安全对账兜底**：
   `ReconciliationService` 每 10 分钟抢锁核对 Redis 库存、MySQL 库存、初始库存减有效订单数。只对确定安全的方向自动修复（如 `REDIS_LOW` 自动补到 MySQL），遇到 `REDIS_HIGH` 或超卖绝不盲目自动扣减，只告警并写 `tb_reconcile_log` 转人工。”

---

### 第 4 段：讲清降级设计与真机验证（6:00 – 8:30）

“所有设计如果不经过压测和故障注入都是纸上谈兵。我们在 M7 专门跑了全套真机压测、F1–F10 故障演练、安全自查和可观测验证：
- **核心压测结果**：
  - 2,000 并发秒杀（库存 100）：**100/100 落单、0 超卖、0 5xx、MySQL/Redis/订单三方 100% 一致**，经 M7 性能调优（消无效 MySQL 读、5s 时间窗缓存、Redis Pipeline、连接池调优）吞吐从 558 提到 **872–1,087 req/s**，P50 从 277ms 降到 **147.6ms**；
  - 100 并发对话 SSE：**100/100 完整无截断、0 5xx**；
  - RAG 50 QPS 混合检索：**500/500、0 错误、P95=242.5ms（< 300ms 达标）**；
  - 混合流量稳定性 0 错误，JVM 堆锯齿回落无泄漏，Hikari 活跃连接稳归 0。
- **F1–F10 故障演练 10/10 真机通过，并且真机抓出了 4 个真实线上级问题**：
  1. 100 并发 SSE 首轮压测暴露 **Java↔Python 双向健康探活风暴**（Java 每次对话同步查 Python `/health`，Python 又反查 Java `/actuator/health` 拖垮并发）→ 改成 Java 3s 单飞健康缓存 + Python `/health?shallow=1` 后立刻 100/100 全通；
  2. F3 停 Broker 演练暴露 `MessageProducer.classify` 把 `RemotingConnectException` 误归类为 `SEND_UNKNOWN` → 精准区分连接拒绝为 `SEND_FAILED`（立即 503 + 回补），超时保留 `SEND_UNKNOWN`，修复后 F3 停 Broker 实测 503 且库存 `10 → 10` 精准回补；
  3. F5 停 Qdrant 实测自动切 `keyword-fallback` 不报错；F8 清空 Redis 后结果接口自动回源 MySQL；F9/F10 重复确认 409、过期确认 410；
  4. M7 安全自查扫出 MyBatis DEBUG 日志打印 `tb_user.phone` 明文 SQL 参数 → 收紧 `com.hmdp.mapper` 为 `INFO`，同时开启了 Python Redis HMAC Nonce 多实例防重放。
- **全链路排障**：Nginx 生成/透传 `X-Trace-Id`，贯穿 Java MDC、MQ header、Python structlog 和审计表；5xx 错误强制 100% 留痕，实测故障注入后 1 秒内可用 `traceId` 定位到具体日志行，监控看板实时触发告警。”

---

### 第 5 段：三个核心取舍与坦诚边界（8:30 – 10:00）

“最后主动汇报三个我认为最关键的架构取舍，以及项目当前的坦诚边界：
1. **取舍一：独立 Python Agent + Java BFF，而不是 Spring AI 内嵌，也不让前端直连 Python**。代价是多一层转发和双栈鉴权，但换来了 Python Agent/LangGraph 生态、独立扩缩容和清晰的零信任边界。
2. **取舍二：秒杀用‘预扣 + 三态发送 + 核查 + 对账’，而不是 RocketMQ 事务消息**。因为预扣在 Redis、落单在 MySQL，不在同一个本地数据库事务里，事务消息解决不了跨资源原子性；而数据库变更类的 `CONTENT_CHANGED` 才用本地消息表 Outbox。
3. **取舍三：克制组件数量，刻意不引入 ES、Milvus、Nacos、Sentinel、K8s**。当前十万级向量和单体规模下，Qdrant 混合检索 + MySQL 索引 + Redis Lua 限流已经足够且排障成本低；所有接口和集合别名已解耦，量级涨 10 倍可以平滑迁移。

同时我们也很坦诚项目的边界：这是一个面向工程验证的项目，未实现真实支付退款闭环和管理端前端页面；RAG 已跑通真实 `text-embedding-v3` + `qwen3-rerank` 72 题评测（Recall@5=1.0、MRR=0.9444、越界拒答率=1.0，见 `my-eval-real-v3.json`），但语料为 48 篇合成数据且公网双接口调用使检索 P95 在 450.9ms；图状态已支持 `CHECKPOINT_BACKEND=redis` 跨实例恢复，多实例下 BM25 本地词频文件仍需在规模化阶段外置共享。”

---

## 三、3 分钟极速版（适合自我介绍后快速亮牌）

1. **一句话定位（20s）**：黑马点评双线改造——RocketMQ 异步秒杀一致性 + 独立 Python/LangGraph 探店 Agent & 混合 RAG。
2. **三条边界（50s）**：Java 管业务与信任边界（BFF + 短期 RSA 委托令牌 + 写操作 Scope 隔离）；Python 管理解编排与混合 RAG（LangGraph 硬预算 + `interrupt()` 确认 + Qdrant Dense/Sparse RRF）；RocketMQ 按业务分级管异步（强可靠交易 / Outbox 同步 / 弱可靠行为画像）。
3. **两个最硬亮点（60s）**：
   - 秒杀三态发送（`SEND_UNKNOWN` 严禁盲补）+ 同事务消费幂等 + 生成列唯一约束 + CAS 超时取消 + 安全对账；
   - 写操作密码学级双重防线（`/chat` 不给 `tools:write`，`/resume` 验 `actionId` 403/409/410 后才签发）+ 同一 `actionId` 作 `Idempotency-Key`。
4. **真机成绩单（50s）**：Java 173 单测（核心覆盖 70.4%）/ Python 210 单测（80%+）；真实 `text-embedding-v3` + `qwen3-rerank` 72 题 Recall@5=1.0、MRR=0.9444、越界拒答 1.0；2,000 并发秒杀 100/100 零超卖三方一致（吞吐翻倍至 872–1,087 req/s）；100 并发 SSE 100/100 无截断；RAG 50 QPS P95=242.5ms；F1–F10 故障演练 10/10 通过并真机修掉 4 个真实坑（双向探活风暴、F3 `RemotingConnectException` 误分类、恢复时 `traceId` 漂移、MyBatis PII 日志）。

---

## 四、不看文档自检卡（面试前 1 分钟默背）

| 维度 | 必须脱口而出的核心点 |
| :--- | :--- |
| **三条边界** | ① Java = 唯一业务与信任边界（Python 无 DB/MQ 凭证）；② Python = 理解/编排/RAG 边界（显式图 + 硬预算）；③ MQ = 异步削峰与事件分级边界（交易强可靠 / 内容 Outbox / 行为弱可靠） |
| **三个取舍** | ① 独立 Python + Java BFF（而非 Spring AI 或直连）；② 预扣+三态+核查+对账（而非事务消息）；③ 克制不引 ES/Milvus/Nacos/Sentinel/K8s |
| **四组硬数字** | ① 单测覆盖：Java 173（70.4%）/ Python 210（80%+）；② 秒杀 2,000 并发：100/100 零超卖、872–1,087 req/s、P50=147.6ms；③ 真实语义 RAG 72 题 Recall@5=1.0 / MRR=0.9444 + 50 QPS P95=242.5ms；④ SSE 100 并发 100/100 + F1–F10 10/10 + 安全自查 0 FAIL |
| **四个真机踩坑** | ① 双向健康探活风暴；② F3 `RemotingConnectException` 三态误分类；③ `interrupt()` 恢复 `traceId` 漂移；④ MyBatis DEBUG 打印明文手机号 + `updateById` 覆盖 `ON UPDATE` |
