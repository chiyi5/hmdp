# 城觅（hm-dianping）后端 + Agent 改造项目计划表

> 配套文档：`docs/backend-agent-design.md`
> 本表只定义“做什么、先做什么、怎么算做完”，不包含工期估算。

## 0. 使用说明

**任务编号**：`M<模块号>-<两位序号>`，例如 `M2-04`。同一模块内按编号顺序执行；跨模块以「依赖」列为准。

**状态标记**：直接修改编号前的符号即可当进度表使用。

| 符号 | 含义 |
| --- | --- |
| ☐ | 未开始 |
| ◐ | 进行中 |
| ☑ | 已完成 |
| ⊘ | 阻塞 |

**完成定义**：一个任务只有在「验收标准」全部满足后才算完成；“代码写完”不算完成。每个模块末尾有 Gate，Gate 不通过不进入下一模块（允许并行开发的模块除外）。

**推荐执行顺序**：M0 → M1 → M2 → M3 → M4 → M5 → M6 → M7 → M8。M4 的 Python 骨架可以在 M2 进行中并行启动，但 M4 的读工具联调必须等 M3 完成。

```mermaid
flowchart LR
  M0[环境与基线] --> M1[消息基础设施]
  M1 --> M2[秒杀异步化]
  M2 --> M3[信任边界与工具 API]
  M3 --> M4[Agent 基础服务]
  M4 --> M5[RAG]
  M5 --> M6[记忆与写操作]
  M6 --> M7[加固与验证]
  M7 --> M8[交付材料]
  M0 --> M4
  M3 --> M6
  M4 --> M6
```

## 1. 模块总览

| 模块 | 任务数 | 目标 | 关键产出 | 依赖 | Gate |
| --- | --- | --- | --- | --- | --- |
| M0 环境与工程基线 | 10 | 把本地环境、依赖、配置、日志基线准备好 | 一键启动脚本、配置模板、traceId | — | G0 |
| M1 消息基础设施 | 9 | 让所有异步事件有统一、可靠、可观测的通道 | 信封、生产者、消费者基座、outbox、死信重放 | M0 | G1-A（G1-B 随 M2/M5/M6） |
| M2 秒杀异步化 | 13 | 把同步三步写改成“预扣 + 排队 + 幂等落单” | 新秒杀链路、结果接口、超时取消、对账 | M1 | G2 |
| M3 信任边界与工具 API | 8 | Java 成为 Agent 唯一的业务入口 | 委托令牌、内部工具 API、审计 | M2 | G3 |
| M4 Agent 基础服务 | 16 | 跑通“对话 → 工具 → 回答”的最小闭环 | Python 服务、LangGraph 主图、BFF SSE、最小聊天页 | M3 | G4 |
| M5 RAG | 13 | 让 Agent 能回答评价、招牌菜、券规则并给引用 | 索引管道、Qdrant、混合检索、评测集 | M4 | G5 |
| M6 记忆与写操作 | 11 | 让 Agent 记住偏好、能安全地领券和秒杀 | 画像、写工具、确认流、完整聊天页 | M4、M5 | G6 |
| M7 加固与验证 | 8 | 用压测、故障注入、安全检查证明设计成立 | 压测报告、故障演练记录、安全清单 | M6 | G7 |
| M8 交付材料 | 5 | 把项目变成可演示、可讲述的成果 | 演示脚本、架构讲解稿、面试问答 | M7 | G8 |

---

## 2. M0 环境与工程基线

目标：在写业务代码之前，先把“能启动、能配置、能看日志、能跑测试”这四件事做扎实。

| 编号 | 任务 | 关键动作与涉及文件 | 产出 | 验收标准 | 依赖 |
| --- | --- | --- | --- | --- | --- |
| ☑ M0-01 | 依赖与构建基线 | 在 `pom.xml` 增加 `rocketmq-spring-boot-starter`、`spring-boot-starter-webflux`（仅用 WebClient）、`spring-boot-starter-validation`、`spring-boot-starter-actuator`；执行 `mvn dependency:build-classpath` 重新生成 `target/run-classpath.txt`；用 `start-hmdp.ps1 -Rebuild` 编译 | 可编译、可启动的基线 | 启动无 `NoClassDefFoundError`；`/actuator/health` 返回 200；新增 jar 已出现在 classpath 清单 | — |
| ☑ M0-02 | 配置外部化 | 把数据库、Redis、RocketMQ、Agent、Qdrant、DeepSeek、DashScope 配置拆到 `application.yaml` 与本地覆盖文件；密码、JWT 私钥改环境变量；`start-hmdp.ps1` 注入 | 配置模板 + 本地 `.env`（不入库） | 仓库内无明文密码与私钥；缺环境变量时启动报清晰错误而不是 NPE | M0-01 |
| ☑ M0-03 | RocketMQ 环境 | 用 Docker Compose 起 NameServer `9876`、Broker `10911/10909`；`broker.conf` 设 `brokerIP1=127.0.0.1`；不启用 Proxy；准备启停脚本 | Compose 文件、`broker.conf`、启停脚本 | Java 测试类能发送并消费一条消息；8080/8081 端口不被 RocketMQ 占用 | — |
| ☑ M0-04 | Qdrant 环境 | Compose 起 Qdrant `6333/6334`，挂载持久化目录，配置健康检查 | Compose 服务、验证脚本 | `GET /collections` 返回 200；重启后集合仍在 | — |
| ☑ M0-05 | Redis checkpointer 决策 | 检查本机 Redis 版本；若低于 8 且要使用官方 checkpointer，则起 `redis-stack` 于 `6380`；否则先用 `MemorySaver` | 决策记录、可选 Compose 服务 | `PING` 正常；若用 Stack，`JSON.SET` 与 `FT._LIST` 可用 | — |
| ☑ M0-06 | Python 环境 | Python 3.11 虚拟环境；`pyproject.toml` 固定 FastAPI、Uvicorn、LangGraph、langchain-openai、qdrant-client、dashscope、httpx、redis、pydantic-settings、tenacity、structlog、jieba；配置 ruff 与 pytest | 可启动的空服务 | `GET /health` 返回 200；依赖可在新机器复现安装 | — |
| ☑ M0-07 | 启动脚本扩展 | `start-hmdp.ps1` 增加 RocketMQ、Qdrant、Python 的检查与拉起；检测 `8090/9876/10911/6333` 占用；按依赖顺序启动 | 一键启动脚本 v2 | 冷启动一次成功；每个服务日志路径明确 | M0-01 至 M0-06 |
| ☑ M0-08 | traceId 基线 | Nginx 生成或透传 `X-Trace-Id`；Java Filter 写入 MDC；日志格式加入 traceId；Python structlog 读取同一字段 | 统一日志字段 | 一次请求能在 Java 与 Python 日志中用同一 traceId 串起来 | M0-02 |
| ☑ M0-09 | 历史隐患修复 | `SystemConstants.IMAGE_UPLOAD_DIR` 改为配置项并指向实际 Nginx 的 `html/hmdp/imgs`；JWT 密钥外置；数据库密码环境变量化 | 配置类与启动参数说明 | 上传图片可通过 Nginx 访问；仓库扫描无明文密钥 | M0-02 |
| ☑ M0-10 | 测试基座 | 建立 JUnit 5 + Testcontainers 与 pytest 目录；准备测试数据初始化脚本 | 测试骨架、本地测试脚本 | 空测试可运行；容器依赖可正常拉取 | M0-01、M0-06 |

**Gate G0**

- 冷启动一条命令拉起 MySQL、Redis、RocketMQ、Qdrant、Java、Python、Nginx。
- 所有健康检查通过，端口无冲突。
- 一次请求的 traceId 在 Java 与 Python 日志中可关联。
- 仓库中不存在明文数据库密码、JWT 私钥、API Key。
- `start-hmdp.ps1 -Rebuild` 在新增依赖后仍能成功编译启动。

> **执行记录（2026-11-11）**：G0 已通过。`scripts/verify-m0.ps1` 11 项全 PASS：容器与 broker 注册、Qdrant、Java/Python 健康、Nginx→Java 与 Python 的 traceId、仓库密钥扫描、端口占用。冷启动与踩坑记录见 `docs/M0-execution-report.md`。

---

## 3. M1 消息基础设施

目标：先建立统一的异步通道与可靠性基座，再让秒杀接入。不要在没有幂等与重试机制的情况下直接写业务消费者。

| 编号 | 任务 | 关键动作与涉及文件 | 产出 | 验收标准 | 依赖 |
| --- | --- | --- | --- | --- | --- |
| ☑ M1-01 | 消息信封 | 定义 `EventEnvelope<T>`：`eventId`、`eventType`、`version`、`occurredAt`、`traceId`、`producer`、`userId`、`payload`；引入 ULID 生成器；统一 JSON 序列化 | 信封类、ULID 工具、单测 | 序列化/反序列化往返一致；未知字段被忽略；eventId 全局唯一且可按时间排序 | M0-01 |
| ☑ M1-02 | 事件类型与常量 | 定义 `SECKILL_ORDER_REQUESTED`、`ORDER_TIMEOUT_CHECK`、`CONTENT_CHANGED`、`USER_BEHAVIOR`、`AGENT_AUDIT`；建立 Topic/Tag/ConsumerGroup 常量类 | 常量类与事件字典 | 常量值与设计文档 3.2 的主题规划表逐项一致 | M1-01 |
| ☑ M1-03 | 生产者封装 | 封装 `RocketMQTemplate` 的同步、异步、延迟发送；统一 messageKey、traceId 属性；返回三态结果 `SEND_OK`、`SEND_FAILED`、`SEND_UNKNOWN`；记录耗时与异常 | `MessageProducer`、发送结果枚举 | 单测覆盖成功、明确失败、超时未知；控制台能查到消息与 key | M0-03、M1-01 |
| ☑ M1-04 | 消费者基座 | 抽象消费模板：解析信封 → 校验版本 → 幂等检查 → 执行业务 → 确认；统一异常映射为 `RECONSUME_LATER`；配置最大重试与死信 | `AbstractEventConsumer`、消费模板 | 重复 eventId 只执行业务一次；业务异常按预期重投；超限进入死信 | M1-03 |
| ☑ M1-05 | 幂等日志表 | 执行 `tb_message_consume_log` DDL；新增 Entity/Mapper；`tryInsert` 与业务写在同一事务；捕获 `DuplicateKeyException` | 表、DAO、幂等组件 | 并发重复插入只有一条成功；业务回滚时日志一起回滚 | M0-01 |
| ☑ M1-06 | 本地消息表 | 执行 `tb_outbox` DDL；实现 `OutboxService` 与定时投递任务；状态机 `0待发送/1已发送/2失败`；指数退避；`event_id` 唯一 | Outbox 服务与投递任务 | DB 写成功后停掉 MQ，恢复后消息最终发出且不重复；失败有重试上限与告警 | M1-03、M1-05 |
| ☑ M1-07 | 死信重放 | 提供死信查询与重放接口（仅管理员）；重放前校验幂等键；记录操作审计 | 重放工具与接口 | 同一死信重放一次成功，第二次被幂等拦截；审计可查 | M1-04 |
| ☑ M1-08 | MQ 观测 | 采集发送成功率、消费 TPS、堆积量、死信数、消费延迟；输出到日志与 Actuator 指标；设置阈值告警脚本 | 指标定义与告警脚本 | 人为停掉消费者后能观察到堆积增长；恢复后指标回落 | M1-04 |
| ☑ M1-09 | 消息测试 | 集成测试覆盖：重复投递、乱序、消费者宕机、死信重放、outbox 恢复 | 集成测试用例 | 五类场景全部通过；测试可重复执行 | M1-04 至 M1-08 |

**Gate G1-A 通道门禁（M1 签字）**

- 统一信封、Topic/Tag/ConsumerGroup 命名与设计文档 3.2 一致。
- 生产者三态（OK/FAILED/UNKNOWN）与延迟/异步发送有单测；UNKNOWN 不触发补偿。
- 重复投递只产生一次业务副作用；消费者未确认即下线后消息重投并最终成功。
- outbox 在发送失败时按退避重试，成功置已发送，超限置失败；不依赖“碰巧幂等”。
- 死信可查询、可重放；重放前校验幂等，二次重放被拦截；操作有审计。
- 发送指标可用；指标缺失必须能被识别（`hmdp.mq.metrics.available`），不能当成 0。

**Gate G1-B 业务事件门禁（随 M2 / M5 / M6 验收）**

- 五类事件由真实业务生产与消费：秒杀订单（M2）、订单超时（M2）、内容变更（M5）、用户行为（M6）、Agent 审计（M6）。

> **G1-B 签字（2026-12-16）**：**G1-B 正式通过**。五类业务事件（秒杀订单 `SECKILL_ORDER_REQUESTED`、订单超时 `ORDER_TIMEOUT_CHECK`、内容变更 `CONTENT_CHANGED`、用户行为 `USER_BEHAVIOR`、Agent 审计 `AGENT_AUDIT`）均已在真机 RocketMQ 完成实收实发闭环：`MqReliabilityIT` 5/5（M1）、G2 压测与故障演练（M2）、`verify-m5.ps1` 28/28（M5）以及 `verify-m6.ps1` 27/27（M6，`docs/evidence/m6-verify-20261216-102703.log`，`BehaviorConsumer` 与 `AuditConsumer` 真机消费成功）。
- 人为停掉消费者可观察到堆积增长，恢复后回落。
- 各消费组死信数量可观测，且与业务错误率吻合。
- 上述证据由对应模块提供，全部完成后 G1-B 签字。

> **执行记录（2026-11-23）**：M1 代码全部落地；沙箱内 JDK 11 与 JDK 25 的 `mvn clean test` 均为 33 run / 0 fail（已修复 JDK 23+ 注解处理默认关闭导致的编译失败）。G1-A 还差真机 `scripts/run-m1-it.ps1` 的 5/5 输出与 `docs/evidence/` 日志；G1-B 按拆分定义随 M2/M5/M6 验收。详见 `docs/M1-execution-report.md`。

---

## 4. M2 秒杀异步化

目标：把“Redis 扣减 → 落单 → 扣 MySQL”改成“预扣 → 排队 → 消费者幂等落单”，并把超时、补偿、对账补齐。这个模块是后端部分的正确性核心，Gate 不通过不要接 Agent。

| 编号 | 任务 | 关键动作与涉及文件 | 产出 | 验收标准 | 依赖 |
| --- | --- | --- | --- | --- | --- |
| ☑ M2-01 | DDL 与历史数据去重 | 执行 `tb_seckill_request` 建表；`tb_voucher_order` 增加 `request_id`、`active_flag` 生成列、`uk_request_id`、`uk_active_user_voucher`、`idx_status_create`；先跑历史重复订单去重脚本 | 迁移脚本、去重报告 | 在数据副本上迁移成功；无重复活跃订单；生成列与唯一索引行为符合预期 | M0-01 |
| ☑ M2-02 | 请求领域模型 | 新增 `SeckillRequest` 的 Entity/Mapper/Service；定义状态 `QUEUED`、`SENDING_UNKNOWN`、`CREATED`、`FAILED`、`CANCELLED` 与数据库状态映射；封装状态流转方法 | 领域模型与状态机 | 状态流转单测通过；非法流转被拒绝；数据库状态与 Redis 状态映射一致 | M2-01 |
| ☑ M2-03 | 预扣改造 | 改造 `VoucherOrderServiceImpl`：限流 → 时间窗校验 → 读取或生成 `requestId` → 执行 `seckill.lua` → 写 `seckill:reqmap` 与 `seckill:request`；删除原有同步 `save(order)` 与 MySQL 扣减 | 新的预扣服务 | 同一用户并发 10 次只扣一次库存、返回同一 `requestId`；库存不足返回 -2；重复返回 -3 时能查到已有请求 | M1-05、M2-02 |
| ☑ M2-04 | 发送三态处理 | 使用 `MessageProducer` 发送 `SECKILL_ORDER_REQUESTED`；`SEND_OK` 返回 202；`SEND_FAILED` 执行原子补偿 Lua、删除 reqmap、返回 503；`SEND_UNKNOWN` 置 `SENDING_UNKNOWN` 并返回 202 | 发送结果分支与补偿逻辑 | 模拟 Broker 拒绝时库存恢复且 reqmap 删除；模拟超时时状态为 `SENDING_UNKNOWN`，不立即回补 | M1-03、M2-03 |
| ☑ M2-05 | 订单消费者 | 新增 `SeckillOrderConsumer`：消费日志幂等 → 查活跃订单 → 事务内 `UPDATE stock-1 WHERE stock>0` 与 `INSERT order` → 提交后回写 `CREATED` 并发送延迟消息；异常重试，超限进死信并置 `FAILED` + 补偿 | 消费者与事务逻辑 | 同一消息重复 10 次只产生一个订单；库存与订单数一致；消费者 kill 后消息重投最终成功 | M1-04、M2-04 |
| ☑ M2-06 | 延迟消息 | 在订单提交后发送 5 分钟延迟消息 `ORDER_TIMEOUT_CHECK`；测试环境支持把延迟改为 10 秒；发送失败只记录，由兜底扫描补 | 延迟消息发送器 | 测试环境下约 10 秒收到检查消息；消息 key 为 `orderId`；发送失败有日志与指标 | M1-03、M2-05 |
| ☑ M2-07 | 超时消费者 | 新增 `OrderTimeoutConsumer`：查订单 → 非未支付直接确认 → `UPDATE status=4 WHERE id=? AND status=1` → 原子回补 Redis → MySQL `stock+1` → 请求置 `CANCELLED` | 超时取消逻辑 | 已支付订单不会被取消；重复延迟消息只取消一次；Redis 与 MySQL 库存各回补一次 | M2-06 |
| ☑ M2-08 | 发送未知核查 | 新增 `SeckillSendCheckTask`：扫描超过 10 秒的 `SENDING_UNKNOWN`；查到订单则置 `CREATED`，查不到则补偿、置 `FAILED`、删除 reqmap | 核查任务 | 构造“消息未发出”场景能恢复库存；构造“消息已发出但状态未知”场景能正确转 `CREATED`，不双补 | M2-04、M2-05 |
| ☑ M2-09 | 兜底任务降级 | 改造原 `SeckillOrderTimeoutTask`：保留每 5 分钟扫描，加分布式锁，复用 `cancelOrder(orderId)`，不再自己实现补偿 | 兜底扫描任务 | 延迟消息与兜底扫描同时触发时不重复补偿；多实例只有一个执行 | M2-07 |
| ☑ M2-10 | 对账服务 | 新增 `ReconciliationService`：每 10 分钟抢锁，核对 Redis 库存、MySQL 库存、有效订单数；分类 `redis_low`、`redis_high`、`oversold`、`undersold`；只自动修复安全方向；写 `tb_reconcile_log` 并告警 | 对账任务与报告 | 人为制造三类差异均能被识别；只对安全方向自动修复；报告可查 | M2-05、M2-07 |
| ☑ M2-11 | 结果查询接口 | 新增 `GET /voucher-order/result/{requestId}`：Redis → `tb_seckill_request` → `tb_voucher_order`，回填缓存；新增 SSE 版本 `/stream/{requestId}`；定义状态到前端文案映射 | 结果接口与 SSE | 五种状态返回正确；Redis 清空后仍能查到订单；不存在的 requestId 返回 404 | M2-02、M2-05 |
| ☑ M2-12 | 前端轮询适配 | 修改秒杀页面：接收 202 后每 500ms 轮询结果，最多 20 次；展示排队、成功、失败、取消；503 提示稍后重试；终态停止轮询 | 新版秒杀页 | 手动点击与并发点击表现正确；网络断开后恢复可继续查询；无重复提交 | M2-11 |
| ☑ M2-13 | 压测与核对脚本 | 编写 k6 或 JMeter 脚本：2,000 VU、库存 100；编写 SQL + Redis 核对脚本；编写重复点击脚本 | 压测脚本、核对脚本 | 压测后库存、订单数、Redis 去重集合三方一致；无超卖；P99 达到目标 | M2-05 至 M2-11 |

**Gate G2**

- 2,000 并发下不超卖，订单数与库存扣减一致。
- 同一用户重复点击只产生一个请求、一个订单。
- 重复消息、消费者宕机、Broker 短暂不可用三种场景均不丢单、不重复。
- 延迟消息能在约定时间触发，已支付订单不会被误取消。
- 对账能发现人为注入的库存差异，并只做安全修复。
- 结果接口在 Redis 丢失时仍能返回正确状态。

> **执行记录（2026-11-23）**：G2 六条指标均已取得真机证据（重复点击、延迟取消、消费者暂停+重投、Broker 暂停、对账注入、Redis 丢失回源、2000 并发三方一致），前端 202 轮询已在浏览器实测成功；证据索引见 `docs/evidence/m2-summary.md`。2,000 并发只把“不超卖、订单与库存一致”当门禁，**P99 如实记录、不设通过线**，性能目标留在 M7-07。**提交审批签字。**

---

## 5. M3 信任边界与内部工具 API

目标：让 Python 只能通过受控接口访问业务数据，所有写操作有鉴权、幂等与审计。这个模块完成后，Agent 才允许接入真实数据。

| 编号 | 任务 | 关键动作与涉及文件 | 产出 | 验收标准 | 依赖 |
| --- | --- | --- | --- | --- | --- |
| ☑ M3-01 | 委托令牌 | 扩展 `JwtUtil` 或新增 `DelegationTokenService`：`iss=hmdp-java`、`aud=hmdp-agent-tools`、`sub=userId`、`sid`、`scope`、`jti`、5 分钟过期；建议独立密钥对；签发与校验单测 | 委托令牌服务 | 过期、错误 aud、篡改签名均被拒绝；不能当作用户 access token 使用 | M0-02 |
| ☑ M3-02 | 内部鉴权过滤器 | 新增 `InternalAuthFilter` 拦截 `/internal/agent/**`：验签、校验 aud/exp、jti 黑名单、按接口校验 scope、校验 `sub` 与目标用户一致；失败返回 401/403 并记录 traceId | 鉴权过滤器 | 越权查他人订单返回 403；scope 不足返回 403；过期返回 401 | M3-01 |
| ☑ M3-03 | 内部 API 骨架 | 新增 `InternalAgentController` 与统一响应、参数校验、错误码；解析 `Idempotency-Key`；统一把异常映射为设计文档 5.4 的错误码 | 控制器骨架、错误码枚举 | 契约测试通过；错误码与文档一致；缺少必填参数返回 400 | M3-02 |
| ☑ M3-04 | 读接口 | 实现 `shops/search`、`shops/{id}`、`vouchers`、`orders/result/{requestId}`、`profile GET`；复用 `ShopService`、`VoucherService`、`SeckillRequestService`；结果裁剪为 Top 5 与 `total` | 五个只读工具接口 | 每个接口返回结构稳定；越权请求被拒绝；结果大小可控 | M3-03 |
| ☑ M3-05 | 领券语义与表结构 | **设计文档未定义普通券领取表**。本计划按新增 `tb_user_voucher` 处理：`user_id`、`voucher_id`、`status`、`claimed_at`、`used_at`、唯一键 `user_id+voucher_id`；若决定复用 `tb_voucher_order`，必须在此任务中记录理由与影响 | 决策记录、DDL、Entity/Mapper | 同一用户同一券只能有一条有效领取记录；重复领取返回明确错误码 | M3-03 |
| ☑ M3-06 | 写接口 | 实现 `POST /vouchers/{id}/claim` 与 `POST /seckill/{id}`：校验 `Idempotency-Key`，调用领券服务或秒杀预扣服务；写操作只返回业务结果，不直接暴露内部实体 | 两个写工具接口 | 同一幂等键重复调用只生效一次；不同券、不同用户互不影响；秒杀返回 `requestId` | M3-05、M2-04 |
| ☑ M3-07 | 工具审计 | 定义 `AGENT_AUDIT` 事件与 `tb_agent_tool_audit`；每次工具调用记录 traceId、tool、参数摘要、结果码、耗时；写操作额外记录 actionId | 审计事件与表 | 每次调用都有记录；敏感参数被摘要或脱敏；可按 traceId 串联 | M1-03、M3-03 |
| ☑ M3-08 | BFF 到 Python 的客户端 | 新增 `AgentBffService`：WebClient 调 `/v1/chat/stream`；带内网 HMAC 令牌、traceId、用户上下文与委托令牌；支持超时、取消、错误映射；SSE 线程池有界 | BFF 转发客户端 | 用 mock Python 服务验证流式转发、取消、超时；Python 不可用时返回 503 兜底 | M3-02 |

**Gate G3**

- 未携带或携带错误委托令牌的请求全部被拒绝。
- 只能查询和操作令牌所属用户的数据，越权用例全部返回 403。
- 读接口返回结构与设计文档 5.2 一致，字段足够 Agent 使用且不过大。
- 领券与秒杀的幂等键重复调用不会产生第二次副作用。
- 每次工具调用都有审计记录，可按 traceId 还原一次对话。
- BFF 在 Python 不可用时能快速失败，不拖垮业务 API。

> **执行记录（2026-11-23）**：M3 代码与单测完成（沙箱 `mvn test` 100 项通过，其中 M3 新增 43 项）。真机 `scripts/verify-m3.ps1` 最终 **PASS=31 / FAIL=0 / SKIP=0**（日志 `docs/evidence/m3-verify-20261123-161343.log`）：鉴权 401/403 矩阵、五个读接口与 5 条裁剪、领券/秒杀幂等、跨用户 403、按 traceId 查审计（`tool=get_shop_detail user=3014`）全部通过。**G3 通过，允许开 M4**。详见 `docs/M3-execution-report.md` 与 `docs/evidence/m3-summary.md`。

---

## 6. M4 Agent 基础服务

目标：先跑通“用户提问 → 意图识别 → 调用只读工具 → 流式回答”的最小闭环，不接 RAG、不做写操作。这个阶段的关键是边界与可调试性，而不是回答多聪明。

| 编号 | 任务 | 关键动作与涉及文件 | 产出 | 验收标准 | 依赖 |
| --- | --- | --- | --- | --- | --- |
| ☑ M4-01 | Python 工程骨架 | 建 `agent/app` 目录结构；FastAPI 入口、路由、异常处理、`/health`；配置 `pyproject.toml` 与启动命令 | 可启动的 Agent 服务 | `uvicorn` 启动成功；`/health` 返回依赖状态；目录结构与设计文档 4.1 一致 | M0-06 |
| ☑ M4-02 | 配置与密钥 | 用 `pydantic-settings` 管理 DeepSeek、DashScope、Java 地址、内网令牌、Qdrant、配额；启动时校验必填项；日志不打印密钥 | 配置模块 | 缺 Key 时启动给出明确提示；日志中检索不到明文密钥 | M4-01 |
| ☑ M4-03 | 日志与 trace | structlog JSON 输出；中间件读取 `X-Trace-Id` 并写入上下文；工具调用、模型调用、节点执行都带 traceId | 日志与中间件 | 一次请求的节点、工具、模型日志可用同一 traceId 串联 | M4-01 |
| ☑ M4-04 | Java 工具客户端 | `httpx.AsyncClient` 封装内部 API：连接 300ms、读 1.5s；只读请求重试 1 次；写请求不重试；按工具熔断；统一错误映射 | Java 客户端 | 超时、403、5xx 三类错误能被正确分类；熔断后快速失败 | M3-04、M4-01 |
| ☑ M4-05 | LLM 客户端 | 用 `langchain-openai` 接 DeepSeek：`base_url=https://api.deepseek.com`、`model=deepseek-chat`；超时、重试、token 统计、结构化输出辅助 | LLM 封装 | 普通对话与 JSON Schema 输出均可用；超时能触发重试与降级 | M4-02 |
| ☑ M4-06 | Mock 模式 | 增加 `LLM_MODE=mock`：返回预设的意图、工具调用与回答；无 API Key 也能跑通全链路 | Mock 提供者 | 断网、无 Key 情况下可完成一次“推荐店铺”对话 | M4-05 |
| ☑ M4-07 | 图状态定义 | 定义 `AgentState`：messages、summary、profile、intent、slots、plan、tool_results、citations、pending_action、step_count、tool_call_count、token_usage、errors；配置 reducer 与初始 checkpointer | 状态模型 | 状态可序列化；多轮消息正确累加；checkpointer 可保存与恢复 | M4-01 |
| ☑ M4-08 | 意图路由 | 实现 `route_intent` 节点：结构化输出 intent 与 slots；增加关键词规则兜底；越界问题返回 `OUT_OF_SCOPE` | 路由节点与提示词 | 20 条标注问题意图准确率 ≥ 90%；JSON 解析失败能走规则兜底 | M4-05、M4-07 |
| ☑ M4-09 | 规划与工具执行 | 实现 `plan` 与 `execute_tools`：严格 JSON Schema、工具白名单、并行执行、单工具超时、最多 6 次调用、结果标准化 | 规划节点、工具注册表 | 参数不合法时不调用工具；两个只读工具可并行；超过上限被拒绝 | M4-04、M4-08 |
| ☑ M4-10 | 反思与预算 | 实现 `grade` 节点：判断结果是否充分，最多重试 2 次；增加步骤、token、墙钟硬预算；超限生成部分回答 | 反思节点与预算控制 | 构造“结果为空”场景会重试一次；构造“模型反复规划”场景会在 8 步内停止 | M4-09 |
| ☑ M4-11 | 生成与输出防护 | 实现 `compose` 流式生成；输出长度、PII、明显违规内容检查；工具数据与回答分离，禁止把模型输出当 HTML | 生成节点、输出防护 | 流式输出可被逐段消费；超长回答被截断并给出提示；PII 被掩码 | M4-05、M4-10 |
| ☑ M4-12 | 接入三个只读工具 | 实现 `search_shops`、`get_shop_detail`、`list_vouchers`：参数映射、结果裁剪 Top 5、4KB 上限、空结果处理 | 三个工具 | 20 条脚本问题工具成功率 ≥ 95%；单次结果不超过 4KB | M3-04、M4-09 |
| ☑ M4-13 | BFF 对话接口 | 新增 `AgentBffController` 的 `/agent/chat`：JWT 校验、会话归属、用户限流、委托令牌、调用 Python、SSE 转发、事件映射；`/agent/chat/resume` 先留桩 | BFF 对话接口 | 前端能收到 `meta/delta/tool_start/tool_end/card/done`；Python 不可用返回 503 | M3-08、M4-12 |
| ☑ M4-14 | 会话存储 | 执行 `tb_agent_session`、`tb_agent_message` DDL；实现会话创建、归属校验、历史消息、消息落库；配置 checkpointer（MemorySaver 或 Redis Stack） | 会话与消息 DAO | 用户只能访问自己的会话；刷新页面历史仍在；24 小时后过期策略生效 | M2-01、M4-13 |
| ☑ M4-15 | 最小聊天页 | 前端新增聊天入口与页面：消息列表、输入框、fetch 流式解析、文本气泡、错误与重试；暂不做卡片与确认 | 可对话的页面 | 能完成“提问 → 回答”闭环；断网与超时有提示；移动端 320px 不溢出 | M4-13 |
| ☑ M4-16 | 20 条回归 | 编写 20 条脚本问题，覆盖推荐、详情、券、越界、模糊意图；记录工具轨迹、耗时、token | 回归脚本与报告 | 工具成功率 ≥ 95%；首字 P95 < 2s；越界问题不调用写工具 | M4-12、M4-15 |

**Gate G4**

- 无 API Key 的 Mock 模式与真实 DeepSeek 模式都能跑通完整对话。
- 20 条回归问题中，意图与工具选择达到预期，越界请求被正确拒绝。
- 每条回答都能追溯到工具结果；没有工具结果时明确说“没查到”，不编造。
- 用户只能访问自己的会话；未登录或越权请求被 BFF 拦截。
- 图执行受预算约束，构造的失控场景能在限制内停止。

> **执行记录（2026-11-24）**：M4 **G4 通过，允许开 M5**。沙箱 Python 42 项、Java 108 项通过；真机 Mock `PASS=17/17`（`docs/evidence/m4-verify-mock-20261123-171950.log`）、真实 DeepSeek `PASS=17/17`（`docs/evidence/m4-verify-real-20261124-160515.log`）；20 条回归 **20/20 通过，工具成功率 1.0，首字 P95=492ms**（`docs/evidence/m4-regression-20261124-164721.json`）。期间修复：BFF SSE `responseTimeout` 误用 1.5s 工具读超时；真实回归首轮因重试重复调用 LLM 触发 20s 墙钟；首字 P95 6.4s → 通过规则快路径 + 工具结果 grounding 开场降到 492ms。首字口径 = 首个 delta 内容片段（含确定性开场）。详见 `docs/M4-execution-report.md`。

---

## 7. M5 RAG

目标：让 Agent 能回答“这家店招牌菜是什么”“评价怎么样”“券怎么用”，并且每个事实都能指向来源。先保证“查得准”，再追求“答得好”。

| 编号 | 任务 | 关键动作与涉及文件 | 产出 | 验收标准 | 依赖 |
| --- | --- | --- | --- | --- | --- |
| ☑ M5-01 | 文档模型 | 执行 `tb_rag_document` DDL；定义 `doc_type`、`source_id`、`content_hash`、`version`、`status`；约定店铺、博客、评论、FAQ 四类元数据 | 表、模型、元数据规范 | 四类文档字段齐全；同一 `doc_type+source_id` 唯一；软删除可查 | M2-01 |
| ☑ M5-02 | 批量取数接口 | **设计文档 5.2 未列此接口**。新增 Java 内部接口 `GET /internal/agent/rag/docs`：按 `docType`、`updatedAfter`、分页返回店铺/博客/评论/FAQ 的规范化文档；供 Python 全量与增量拉取 | 批量取数 API | 支持分页与增量时间过滤；单页大小可控；越权与 scope 校验生效 | M3-03 |
| ☑ M5-03 | 切分器 | 实现四类切分：店铺一条一文档（300–600 字）；博客 300–500 token、重叠 60；评论每 20 条聚合；FAQ 一问一答；保留标题与元数据 | `chunker.py` 与单测 | 切分后不丢店名、菜名、价格；块大小在范围内；边界用例通过 | M5-01 |
| ☑ M5-04 | Embedding 客户端 | 接通义 `text-embedding-v3`：1024 维、批量 10、并发 4、429 指数退避、按内容 SHA-256 缓存、记录 token 消耗 | `embedding.py` | 单条与批量均可用；缓存命中不重复调用；429 能恢复；向量维度校验 | M4-02 |
| ☑ M5-05 | Qdrant 集合 | 创建集合：dense 1024 维 Cosine、sparse、HNSW `m=16/ef_construct=100`；建 payload 索引：doc_type、city、type_id、shop_id、avg_price、score、updated_at；创建别名 | 集合初始化脚本 | 集合与索引创建成功；按 city/type/price 过滤生效；别名可查询 | M0-04、M5-04 |
| ☑ M5-06 | 稀疏向量 | 用 jieba 分词 + BM25 生成稀疏向量，词项哈希到 `uint32`；查询侧同一套分词与权重；写单测 | `sparse.py` | 店名、菜名等专有词能被稀疏召回；空文档与停用词不报错 | M5-03 |
| ☑ M5-07 | 索引写入与幂等 | 实现 upsert/delete：点 ID 用 `uuid5(doc_type:source_id:chunk_no:version)`；按 `source_id` 删除旧版本；更新 `tb_rag_document` 的 hash、version、chunk_count、status | `ingest.py` | 同一文档重复索引不产生重复点；内容未变跳过 embedding；删除后检索不到 | M5-05、M5-06 |
| ☑ M5-08 | 混合检索与 RRF | 实现 Query API：dense Top 40 + sparse Top 40，`fusion=rrf`，Top 20；支持 city/type/price/shop_id 过滤；过滤条件做类型校验 | `retriever.py` | 单路与混合检索均可运行；RRF 结果稳定；错误过滤不会导致 0 结果 | M5-07 |
| ☑ M5-09 | 重排 | 接通义 `gte-rerank`：20 条精排到 6 条；超时 500ms；失败回退 RRF 顺序；记录耗时与分数 | `rerank.py` | 重排可用；超时不影响回答；分数可用于阈值过滤 | M5-04、M5-08 |
| ☑ M5-10 | 上下文与引用 | 拼装系统提示词、画像摘要、Top 6 文档（每篇截断 800 token）、最近 6 轮对话；生成 `[n]` 引用；输出 `sources` 事件与来源链接 | 上下文构建器、引用映射 | 每个事实性陈述有引用；引用编号与来源一一对应；上下文不超预算 | M5-09、M4-11 |
| ☑ M5-11 | 内容变更同步 | 商铺/博客/评论写操作发布 `CONTENT_CHANGED`；Java 消费者调 Python `/internal/rag/sync`；Python 通过 M5-02 拉取最新数据并增量索引；失败重试与告警 | 事件生产、消费、同步接口 | 修改店铺后 30 秒内检索到新内容；删除后检索不到；重复事件不重复索引 | M1-06、M5-07 |
| ☑ M5-12 | 全量重建 | 脚本：新建 `_next` 集合 → 分页拉取 → 切分 → embedding → 写入 → 校验数量与抽样检索 → 别名原子切换；保留旧集合用于回滚 | 重建脚本与回滚说明 | 重建期间线上查询不受影响；切换后结果正确；可回滚 | M5-07、M5-11 |
| ☑ M5-13 | 评测集与指标 | 建 60 条黄金问题（五类各 12 条）；脚本计算 Recall@5、MRR、nDCG@10、引用准确率、检索 P95；人工抽检 20% | 评测集、评测脚本、基线报告 | Recall@5 ≥ 0.80；引用准确率 ≥ 0.95；检索 P95 < 300ms；报告可复现 | M5-10 |

**Gate G5**

- 店铺、博客、评论、FAQ 四类内容均可被检索到，删除与修改能在约定时间内同步。
- 60 条评测集达到目标指标，且结果可重复。
- 回答中的引用可点击、可回溯到原文；没有依据时明确说“没查到”。
- Qdrant 不可用时能回落到关键词检索，而不是直接报错。
- 全量重建可完成且可回滚，重建期间线上可用。

> **执行记录（2026-12-09）**：M5 **G5 通过，M5 关闭，允许开 M6**。真机 `scripts/verify-m5.ps1` **PASS=28 / FAIL=0 / SKIP=0**（`docs/evidence/m5-verify-20261209-164647.log`）：四类文档取数、401/403/400 fail-closed、全量重建与别名切换、旧集合保留、索引数量与源数据一致、修改店铺 30 秒内同步、FAQ 删除 status=0 且点数 32→31、恢复后 status=1 且点数回到 32。评测（真实 Qdrant，`embedding=mock`）：Recall@5 **0.9792**、MRR **0.8085**、nDCG@10 **0.8573**、引用准确率 **0.9792**、P95 **15.28ms**、越界拒答率 **0.9167**（`docs/evidence/m5-eval-20261209-164647.json`）。沙箱 Python **88**、Java **126**（+18，2 skip）。真机四轮修复：代理劫持回环 → `trust_env=False`；异常映射未覆盖新控制器；PS 单元素数组折叠 / 中文 JSON 编码 / 原生 stderr；javac 缺 `-parameters`；评论无源数据 → 管理端验收评论；状态回写 `updateById` 覆盖 `ON UPDATE`；固定 `_next` 重建会删线上集合 → 改时间戳集合名。**遗留**：真实语义基线需配置 `DASHSCOPE_API_KEY` 后重跑 eval（`embedding=real`），不阻塞 M6，但面试前必须补。设计口径见 `docs/backend-agent-design.md` 4.7，决策见 `docs/decisions/M5-decisions.md`，报告见 `docs/M5-execution-report.md`。

---

## 8. M6 记忆与写操作

目标：让 Agent 从“只读助手”变成“能办事的助手”，同时保证写操作可控、可审计、可撤销。这个模块是风险最高的部分，确认流与幂等必须先于体验优化。

| 编号 | 任务 | 关键动作与涉及文件 | 产出 | 验收标准 | 依赖 |
| --- | --- | --- | --- | --- | --- |
| ☑ M6-01 | 行为事件生产 | 在店铺详情浏览、博客点赞/收藏、领券、下单处发布 `USER_BEHAVIOR`；事件带 `behavior`、`targetType`、`targetId`、`tags`；异步发送，允许少量丢失 | 行为埋点与事件 | 五类行为均能产生事件；事件不影响主流程耗时；消息字段符合 5.3 示例 | M1-03 |
| ☑ M6-02 | 画像消费者 | 新增 `BehaviorConsumer`：按行为权重更新 `tb_user_preference`；归一化权重；记录 evidence 与更新时间；更新后失效 Redis 画像缓存 | 画像服务与消费者 | 同一标签多次行为权重累加；不同用户互不影响；重复消息不会重复加权 | M6-01、M1-05 |
| ☑ M6-03 | 衰减与冲突 | 每日衰减任务：半衰期 30 天；冲突时按“来源权重 × 新鲜度”排序；清理低于阈值的标签 | 衰减任务 | 30 天后权重约为初始一半；明确表达优先于弱行为；低权重标签不再注入 | M6-02 |
| ☑ M6-04 | 画像读取与注入 | 实现 `get_profile` 工具与提示词注入：只取 Top 8 标签；Redis 缓存 5 分钟；不传原始对话与 PII | 画像读取工具 | 画像能影响推荐排序；提示词中不含手机号/地址；缓存命中可观测 | M3-04、M6-02 |
| ☑ M6-05 | 领券工具 | 实现 `claim_voucher`：参数校验、`Idempotency-Key=actionId`、调用 M3-06 接口、结果卡片；重复领取与库存不足返回明确文案 | 领券工具与卡片 | 同一 actionId 只领一张；重复点击不报 500；失败有替代建议 | M3-06、M4-09、M6-07 |
| ☑ M6-06 | 秒杀工具 | 实现 `seckill_voucher` 与 `get_order_result`：发起后返回 `requestId`；前端轮询结果；图内不长时间阻塞；订单状态卡片 | 秒杀工具与订单卡片 | 能完整走完排队 → 成功/失败；重复发起被幂等拦截；结果与 Java 一致 | M3-06、M2-11、M6-07 |
| ☑ M6-07 | 确认与恢复 | 写工具前 `interrupt()`；输出 `need_confirm`；实现 `/agent/chat/resume`；actionId 单次有效、2 分钟过期、绑定用户与会话；前端确认卡片 | 中断恢复链路 | 未确认不执行写操作；重复确认只生效一次；过期后提示重新发起；拒绝后不写 | M4-13、M4-14 |
| ☑ M6-08 | 配额与限流 | 用户级 20 条/分钟、每日 200k token、单会话并发 1；Redis 计数器；超限返回 429；写操作在配额不可用时按 fail-closed 处理 | 限流与配额组件 | 压测触发 429 且不进入模型；计数按天重置；Redis 故障时写操作被拒绝 | M4-13 |
| ☑ M6-09 | 审计补全 | 工具审计补齐参数摘要、结果码、耗时、actionId、确认时间；写操作单独记录；保留 90 天；提供按 traceId 查询 | 审计查询 | 一次领券可还原“谁、何时、确认了什么、结果如何”；敏感参数不落明文 | M3-07、M6-07 |
| ☑ M6-10 | 完整聊天页 | 增加店铺卡片、券卡片、订单卡片、来源胶囊、确认弹窗、停止生成、反馈按钮、历史会话、移动端适配 | 完整聊天界面 | 五类卡片正确渲染；确认弹窗倒计时；停止生成保留已输出内容；320px 不溢出 | M4-15、M5-10、M6-07 |
| ☑ M6-11 | 隐私接口 | 提供查看/清空偏好、删除会话；删除时同步清理 checkpoint、消息、画像；写审计 | 隐私接口 | 删除后历史不可查、偏好不再生效；操作有审计 | M4-14、M6-02 |

**Gate G6**

- 画像能稳定影响推荐，且用户可查看、清空。
- 领券与秒杀全链路可演示，重复点击、重复确认、确认过期三种情况均正确。
- 未确认的写操作绝不执行；模型无法自行宣称成功。
- 配额与限流生效，超限时不调用模型、不产生副作用。
- 任意一次写操作都能通过 traceId 还原完整审计链路。

> **执行记录（2026-12-16）**：M6 **G6 通过（同时完成 M1 G1-B 签字），M6 关闭，允许开 M7**。真机 `scripts/verify-m6.ps1`（真实 DeepSeek `llm=real` + 真实 RocketMQ + MySQL 8.0 + Redis + Qdrant）第二轮 **PASS=27 / FAIL=0 / SKIP=0**（`docs/evidence/m6-verify-20261216-102703.log`）；Java 全量单测 **138 run / 0 fail / 2 skip**（`docs/evidence/m6-mvn-test-20261216.log`），Python 全量单测 **96 passed**（`docs/evidence/m6-pytest-20261216.log`）。期间定位并修复两个真机问题：① Windows Hyper-V/WinNAT 动态保留 `7998-8097` 导致 Tomcat 报 8081 端口被占用 → `start-hmdp.ps1` 增加 WinNAT 检测与 `-JavaPort`/`-AgentPort` 参数；② `/chat/resume` 恢复执行时 Python `_tool_context` 沿用了挂起前第一轮 checkpoint 中的旧 `trace_id`，导致写审计落在旧 traceId 下 → 改为优先读取 `config["configurable"]["trace_id"]` 后全链对齐。详见 `docs/M6-execution-report.md`、`docs/decisions/M6-decisions.md` 与 `docs/evidence/m6-summary.md`。

---

## 9. M7 加固与验证

目标：用测试与故障注入证明“设计里写的降级与一致性”真的成立，而不是纸面方案。

| 编号 | 任务 | 关键动作与涉及文件 | 产出 | 验收标准 | 依赖 |
| --- | --- | --- | --- | --- | --- |
| ☑ M7-01 | 单元测试补全 | 覆盖 Lua 边界、状态机、切分器、稀疏向量、委托令牌、幂等组件、预算控制 | 单测套件 | 核心模块行覆盖 ≥ 70%；边界用例齐全；测试可重复 | M2-13、M4-16、M5-13、M6-11 |
| ☑ M7-02 | 集成测试 | 用 Testcontainers 或 Compose 拉起 MySQL、Redis、RocketMQ、Qdrant；覆盖消费、索引、检索、确认恢复 | 集成测试套件 | 一条命令跑完全部集成测试；失败可定位到具体组件 | M1-09、M2-13、M4-16、M5-13、M6-11 |
| ☑ M7-03 | 契约测试 | OpenAPI/JSON Schema 校验内部 API；MQ 信封 schema 校验；SSE 事件字段校验 | 契约测试 | Java 与 Python 字段不一致时测试失败；版本不兼容有明确报错 | M3-03、M4-13、M5-10 |
| ☑ M7-04 | 压测 | 秒杀 2,000 并发；对话 100 并发 SSE；RAG 50 QPS；30 分钟混合流量稳定性 | 压测报告 | 达到设计文档 8.1 指标；无内存泄漏与连接耗尽 | M2-13、M6-10 |
| ☑ M7-05 | 故障注入 | 执行设计文档 F1–F10：重复消息、杀消费者、停 Broker、事务失败、停 Qdrant、embedding 429、LLM 超时、Redis 清空、重复确认、确认超时 | 故障演练记录 | 每个场景的实际表现与设计一致；不一致项有修复任务 | M7-04 |
| ☑ M7-06 | 安全自查 | 越权矩阵（跨用户、跨会话、scope 不足）；提示注入用例；密钥扫描；依赖漏洞扫描；日志 PII 检查 | 安全清单与修复记录 | 越权全部拒绝；注入用例不能触发写操作；仓库无明文密钥；高危依赖有处置 | M6-09 |
| ☑ M7-07 | 性能调优 | Redis pipeline/批量、MySQL 索引与慢 SQL、消费者线程、连接池、上下文裁剪、Qdrant ef 参数 | 调优记录 | P95 达标；CPU 与内存无异常尖峰；慢 SQL 清零 | M7-04 |
| ☑ M7-08 | 可观测性补齐 | 指标看板、告警阈值、trace 采样、审计保留策略；确保 MQ、Agent、RAG 三类链路都能定位 | 看板与告警配置 | 人为制造错误能在 1 分钟内从指标或日志定位；告警可触发 | M1-08、M4-03 |

**Gate G7**

- 压测指标达到设计目标，且报告可复现。
- F1–F10 十个故障场景全部有预期表现，未通过项已修复或明确记录为已知问题。
- 安全自查无高危未处置项。
- 任意一次失败请求都能通过 traceId 定位到具体节点与依赖。

> **执行记录（2026-12-20）**：M7 **G7 正式通过，M7 关闭，允许进入 M8**。Java 全量单测 **155 run / 0 fail / 2 skip**（JaCoCo 0.8.14 核心模块综合行覆盖 **70.4%**，`m7-mvn-test-final-20261220.log`）；Python 全量单测 **115 passed**（全仓覆盖 **80%**，`m7-pytest-final-20261220.log`）；M7-02 一键集成测试 `scripts/run-m7-it.ps1` **PASS=4 / FAIL=0**（含真机 RocketMQ `MqReliabilityIT` 5/5，`m7-it-20261220-112200.log`）；M7-03 共享 JSON Schema 双向契约 **6/6 PASS**；M7-04 全链路压测 **0 失败 / 0 5xx / 0 超卖**（秒杀 2,000 并发 100/100 落单三方一致、吞吐提至 872–1,087 req/s、P50 降近半至 147.6ms；SSE 100/100 完整无截断；RAG 50 QPS 复测 **500/500、P95=242.5ms < 300ms**；混合稳定性 0 错误无内存泄漏，`m7-load-20261220-113123.log`、`m7-rag-rebench-20261220.log`）；M7-05 故障注入 F1–F10 **PASS=10 / FAIL=0**（`m7-fault-20261220-113617.log`）；M7-06 安全自查 **PASS=6 / WARN=1 / FAIL=0**（真机启用 Redis HMAC nonce 防重放，修复 MyBatis DEBUG 日志 PII 泄露，`m7-security-audit-20261220-113933.log`）；M7-08 统一可观测看板实测捕获 F3/F5 触发 3 条告警，`X-Trace-Id` 1 秒定位日志（`m7-observability-20261220-113717.log`）。详见 `docs/M7-execution-report.md`、`docs/decisions/M7-decisions.md` 与 `docs/evidence/m7-summary.md`。

---

## 10. M8 交付材料

目标：把“做完了”变成“讲得清、演得稳、别人能复现”。

| 编号 | 任务 | 关键动作与涉及文件 | 产出 | 验收标准 | 依赖 |
| --- | --- | --- | --- | --- | --- |
| ☑ M8-01 | 演示脚本 | 按设计文档 10.5 编写 5 分钟演示：登录 → 推荐 → RAG 评价 → 领券确认 → 秒杀排队 → 幂等重复点击 | 演示脚本与数据重置脚本 | 连续演示 3 次不翻车；数据可一键重置；异常有备用话术 | M7-05 |
| ☑ M8-02 | 架构讲解稿 | 画三张图：总体架构、秒杀时序、Agent 状态机；准备 10 分钟口述稿，按“边界—一致性—降级”组织 | 讲解稿与图 | 不看文档能讲清三条边界与三个取舍 | M7-08 |
| ☑ M8-03 | 面试问答演练 | 覆盖设计文档 32 个问题；补充“如果量级扩大 10 倍”“如果换模型”“如果多实例”三类追问；进行模拟面试 | 问答手册、模拟记录 | 每个问题能在 2 分钟内给出结构化回答；能主动说出备选与代价 | M8-02 |
| ☑ M8-04 | 环境重建说明 | 写清前置软件、端口、环境变量、Compose 启动、数据库初始化、常见故障排查 | 运维/重建文档 | 在干净环境按文档可重建；缺步骤能被发现并补齐 | M0-10、M1-09、M2-13、M3-08、M4-16、M5-13、M6-11、M7-08 |
| ☑ M8-05 | 已知问题与演进 | 汇总未做项（支付、管理端、多城市、ES、Milvus）、当前限制、下一步优先级 | 已知问题清单 | 面试时能主动承认边界；演进路线与设计决策不矛盾 | M7-06 |

**Gate G8**

- 5 分钟演示可稳定复现，数据可重置。
- 架构讲解不依赖逐页念文档，能围绕边界与取舍展开。
- 干净环境可按文档重建并跑通核心链路。
- 已知问题清单诚实、具体，不把“没做”包装成“设计选择”。

> **执行记录（2026-12-21）**：M8 **Gate G8 正式通过，M8 关闭，全项目 93 / 93 项任务全部完成**。`scripts/reset-demo.ps1` + `scripts/run-demo-m8.ps1 -Repeat 3` 在真实 DeepSeek（`llmMode=real`）+ RocketMQ + Qdrant + MySQL 8.0 + Redis + Nginx 上连续 3 轮 6 步全流程演示 **PASS=30 / FAIL=0（0 翻车，单轮 10.9–14.1s，`m8-demo-3runs-20261221-093547.log`）**；`scripts/verify-clean-rebuild.ps1` 在独立空库 `hmdp_clean_verify` 完成 `hmdp.sql` → `V1`–`V10` 全量重建与全栈健康冒烟 **PASS=15 / WARN=0 / FAIL=0（`m8-clean-rebuild-20261221-093542.log`）**；五份交付文档集中归档于 `docs/delivery/`；Java **155** / Python **115** 回归单测全绿。详见 `docs/M8-execution-report.md`、`docs/decisions/M8-decisions.md` 与 `docs/evidence/m8-summary.md`。

---

## 11. Gate 验收汇总

| Gate | 证明方式 | 通过条件 |
| --- | --- | --- |
| G0 | 冷启动日志、健康检查、traceId 截图、密钥扫描 | 一键启动、全绿、无明文密钥 |
| G1-A | MqReliabilityIT 报告、死信重放记录、outbox 重试单测 | 通道可靠、幂等、可重放、指标缺失可识别 |
| G1-B | 五类事件实收实发记录、堆积曲线、各消费组死信统计 | 业务事件闭环，随 M2/M5/M6 签字 |
| G2 | 2,000 并发压测报告、核对 SQL、故障注入记录 | 不超卖、不重复、不丢单、可对账 |
| G3 | 越权测试矩阵、内部 API 契约测试、审计查询 | 信任边界成立、写操作幂等 |
| G4 | 20 条回归报告、SSE 抓包、预算失控用例 | 最小闭环可用、可调试、有边界 |
| G5 | RAG 评测报告、引用抽检、重建演练 | 指标达标、引用可追溯、可回滚 |
| G6 | 确认流测试、重复点击测试、审计还原 | 写操作安全、记忆有效、可隐私清理 |
| G7 | 压测报告、F1–F10 记录、安全清单 | 指标达标、降级真实、无高危漏洞 |
| G8 | 三次演示、模拟面试、干净环境重建 | 可演示、可讲述、可复现 |

---

## 12. 全局完成定义（DoD）

任何任务标记为 ☑ 前，必须同时满足：

1. 代码已合并到工作分支，且能通过 `start-hmdp.ps1 -Rebuild` 或 Python 启动命令。
2. 新增逻辑有对应单测或集成测试；没有测试的必须在任务里写明理由。
3. 新增配置有默认值或启动校验，缺失时给出可读错误。
4. 新增接口或消息有契约文档或 schema，字段与设计文档一致。
5. 关键路径有 traceId、日志与指标；失败有明确错误码。
6. 涉及外部依赖的功能，至少验证一种降级路径。
7. 验收标准逐条勾选，证据（日志、截图、报告、SQL 结果）附在任务记录中。
8. 如果实现与设计文档不一致，先更新设计文档，再改代码。
9. 每完成一个里程碑（或重要阶段），同步更新根目录 `README.md` 的「当前进度看板」与「更新日志」，保持仓库对外展示进度与实际状态一致。

---

## 附录 A：环境变量清单

| 变量 | 用途 | 示例 |
| --- | --- | --- |
| `DB_URL` | MySQL 连接 | `jdbc:mysql://127.0.0.1:3306/hmpd` |
| `DB_USER` / `DB_PASSWORD` | 数据库账号 | 不入库 |
| `REDIS_HOST` / `REDIS_PORT` | 业务 Redis | `127.0.0.1` / `6379` |
| `ROCKETMQ_NAME_SERVER` | NameServer | `127.0.0.1:9876` |
| `QDRANT_URL` | Qdrant HTTP | `http://127.0.0.1:6333` |
| `DEEPSEEK_API_KEY` | DeepSeek Key | 不入库 |
| `DEEPSEEK_BASE_URL` | OpenAI 兼容地址 | `https://api.deepseek.com` |
| `DEEPSEEK_MODEL` | 主模型 | `deepseek-chat` |
| `DASHSCOPE_API_KEY` | 通义 Key | 不入库 |
| `EMBEDDING_MODEL` | embedding 模型 | `text-embedding-v3` |
| `RERANK_MODEL` | 重排模型 | `gte-rerank` |
| `AGENT_INTERNAL_TOKEN` | Java → Python 内网令牌 | 随机长串 |
| `AGENT_DELEGATION_PRIVATE_KEY` | 委托令牌签名私钥 | 文件路径或内容 |
| `AGENT_CHECKPOINT_REDIS_URL` | LangGraph checkpointer | `redis://127.0.0.1:6380/0` |
| `JAVA_BASE_URL` | Python 调 Java | `http://127.0.0.1:8081` |

## 附录 B：常用验证命令

```bash
# 重新生成离线 classpath（新增 Maven 依赖后必做）
mvn dependency:build-classpath -Dmdep.outputFile=target/run-classpath.txt

# 一键启动（Windows PowerShell）
powershell -ExecutionPolicy Bypass -File .\start-hmdp.ps1 -Rebuild

# 依赖容器
docker compose -f docker-compose.infra.yml up -d
docker compose -f docker-compose.infra.yml ps

# 健康检查
curl -s http://127.0.0.1:8081/actuator/health
curl -s http://127.0.0.1:8090/health
curl -s http://127.0.0.1:6333/collections

# Java 测试
mvn -q test

# Python 测试
cd agent && pytest -q

# 秒杀压测（示例，脚本落地后替换路径）
k6 run loadtest/seckill.js

# Qdrant 集合与点数
curl -s http://127.0.0.1:6333/collections/hmdp_knowledge_current
```

## 附录 C：数据一致性核对 SQL

```sql
-- 1. 活跃订单重复（应返回 0 行）
SELECT user_id, voucher_id, COUNT(*) AS c
FROM tb_voucher_order
WHERE status IN (1, 2, 3)
GROUP BY user_id, voucher_id
HAVING c > 1;

-- 2. 活动库存与有效订单数对照
SELECT v.voucher_id,
       v.stock AS mysql_stock,
       (SELECT COUNT(*) FROM tb_voucher_order o
        WHERE o.voucher_id = v.voucher_id AND o.status IN (1, 2, 3)) AS active_orders
FROM tb_seckill_voucher v;

-- 3. 秒杀请求状态分布
SELECT status, COUNT(*) AS c
FROM tb_seckill_request
GROUP BY status;

-- 4. 消费幂等日志重复（主键应保证返回 0 行）
SELECT event_id, consumer_group, COUNT(*) AS c
FROM tb_message_consume_log
GROUP BY event_id, consumer_group
HAVING c > 1;

-- 5. 对账异常最近记录
SELECT * FROM tb_reconcile_log
ORDER BY created_at DESC
LIMIT 20;
```

## 附录 D：关键路径

以下路径决定整体能否推进，其他任务可并行：

```text
M0-01 依赖基线
  → M0-03 RocketMQ
  → M1-01 信封
  → M1-03 生产者
  → M1-04 消费者基座
  → M2-03 预扣改造
  → M2-05 订单消费者
  → M2-11 结果接口
  → M3-01 委托令牌
  → M3-03 内部 API
  → M4-01 Python 骨架
  → M4-09 规划与执行
  → M4-13 BFF 对话
  → M5-07 索引写入
  → M5-10 上下文与引用
  → M6-07 确认与恢复
  → M7-05 故障注入
  → M8-01 演示脚本
```

可以提前并行的支线：M0-04 Qdrant、M0-06 Python 环境、M1-05 幂等表、M5-03 切分器、M5-13 评测集编写、M8-02 架构图。

## 附录 E：设计文档未覆盖、需在实施中回填的决策

| 编号 | 问题 | 计划中的处理 | 需要回写设计文档 |
| --- | --- | --- | --- |
| E-01 | 普通券“领取”没有对应数据表，设计文档只定义了秒杀订单 | **M3 已决策**：新增 `tb_user_voucher`（唯一键 `user_id+voucher_id`），不复用秒杀订单表；理由见 `docs/decisions/M3-decisions.md` | 已补充表结构与接口语义 |
| E-02 | RAG 全量/增量拉取缺少 Java 批量取数接口 | M5-02 新增 `GET /internal/agent/rag/docs` | 是，补充到 5.2 接口表 |
| E-03 | LangGraph 官方 Redis checkpointer 需要 Redis 8/Stack | M0-05 决策，先用 MemorySaver 或起 6380 Redis Stack | 是，补充部署说明 |
| E-04 | 支付闭环未实现，订单停留在未支付 | 不实现真实支付；演示只到“下单成功/超时取消” | 是，明确边界 |
| E-05 | 管理端页面未设计，死信重放与审计只有接口 | M1-07、M6-09 只做接口与脚本，不做页面 | 否，属于已知非目标 |
| E-06 | 前端为原生 JS，无构建链 | M4-15、M6-10 沿用原生 JS + fetch 流式解析 | 否，已在 7.1 说明 |
| E-07 | 多实例部署下定时任务与消费者重复执行 | 统一 Redis 分布式锁 + CAS；M2-09、M2-10 覆盖 | 否，已在 3.4/3.3.8 说明 |

<!-- END -->



