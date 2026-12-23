# M1 执行报告（修订版）

> 计划：`docs/project-plan.md` 第 3 节
> 决策：`docs/decisions/M1-decisions.md`
> 设计：`docs/backend-agent-design.md` 3.1 / 3.2 / 3.7 / 3.9
> 执行：2026-11-23

## 1. 结论

M1-01 至 M1-05 已实现并通过单元测试；M1-06 至 M1-09 的代码与测试已修正并落地。**G1-A 尚未签字**：`MqReliabilityIT` 的 5 个用例还没有真机执行记录（沙箱无 Docker/MySQL），outbox 真实断 Broker 的补发也未验证。**G1-B 按拆分定义随 M2/M5/M6 验收。**

沙箱内验证：`mvn compile` 通过；`mvn test` 33 项通过、0 失败（外部依赖用例按设计跳过）；IT 启用方式已验证（设置环境变量后会真正进入测试，而不是静默跳过）。

## 2. 任务状态

| 编号 | 状态 | 说明 |
| --- | --- | --- |
| M1-01 | ☑ | 信封、ULID、JSON codec；单测覆盖往返、未知字段、唯一与时间有序。 |
| M1-02 | ☑ | 常量与设计 3.2 逐项一致，单测锁定。 |
| M1-03 | ☑ | 三态发送、延迟/异步、key、traceId、指标；单测覆盖 OK/FAILED/UNKNOWN。 |
| M1-04 | ☑ | 消费基座：解析 → 版本 → 幂等+业务同事务 → 重投；单测覆盖重复、首次、失败。 |
| M1-05 | ☑ | 幂等表 DDL、Mapper、`DuplicateKeyException` 识别；单测覆盖。 |
| M1-06 | ◐ | outbox 状态机、退避、超限、锁续租已完成，重试状态机有单测；真实断 Broker 补发待 M7 故障注入或手工演练。 |
| M1-07 | ◐ | 死信查询/重放/幂等/审计/鉴权已完成；真实死信重放待 IT。 |
| M1-08 | ◐ | 指标、可用性 gauge、单例 admin 采集、fail-closed 检查脚本已完成；真实堆积观测属于 G1-B，随 M2 验收。 |
| M1-09 | ◐ | 33 项单测通过；`MqReliabilityIT` 5 个用例已就绪，待真机执行。 |

图例：☑ 已完成并有沙箱证据；◐ 代码完成、待真机证据。

## 3. 本轮修复（针对审批意见）

1. **IT 启用方式**：确认 `@EnabledIfEnvironmentVariable` 只读操作系统环境变量。文档与命令统一改为 `$env:RUN_MQ_IT="true"`；已用沙箱验证：设置该变量后测试会真正启动并因缺 Docker 失败，而不是 0 用例的假成功。
2. **测试消费组隔离**：IT 使用 `hmdp-it-events-consumer`、`hmdp-it-duplicate-consumer`、`hmdp-it-kill-*`、`hmdp-it-dlq-consumer`；`DeadLetterService` 对生产组白名单 + `hmdp-it-*` 前缀放行，不再往 `hmdp-audit-consumer` 的真实死信队列塞测试数据。
3. **五个 IT 用例**：五类事件收发、重复投递只处理一次、未确认即下线后重投成功、outbox 发送失败后按退避恢复并最终置已发送、死信重放与二次幂等拦截。
4. **outbox 锁**：批量 100 → 20，锁 TTL 30s → 120s，并在发送间隙按 TTL/3 续租；续租失败立即停止本轮。重试状态机新增 4 项单测（失败退避、成功置 1、超限置 2、拿不到锁不执行）。
5. **指标采集**：`MqBacklogTask` 复用单例 `DefaultMQAdminExt`，`@PreDestroy` 关闭；新增 `hmdp.mq.metrics.available{group}`，区分“采集失败”和“值为 0”。
6. **健康脚本**：补 UTF-8 BOM；`Get-MetricValue` 指标缺失返回 `null`，默认 FAIL，只有显式 `-AllowMissingMetrics` 才降级为 WARN，不再 fail-open。
7. **门禁口径**：G1 拆为 G1-A（通道，M1 签字）与 G1-B（业务事件，随 M2/M5/M6），理由与边界写入 `docs/decisions/M1-decisions.md` 并同步计划表。
8. **决策留痕**：新增 `docs/decisions/M1-decisions.md`，覆盖建表方式、管理接口 fail-closed、outbox 边界、UNKNOWN 不补偿、同事务幂等、门禁拆分、测试隔离、锁时效、指标语义、Maven 注解处理、指标断言口径。
9. **Maven 编译入口修复**：`pom.xml` 增加 `annotationProcessorPaths`，并在 JDK ≥ 23 的 profile 中追加 `-proc:full`；干净副本上 JDK 11 与 JDK 25 的 `mvn clean test` 均为 33 run / 0 fail。此前 `mvn test` 在 JDK 25 上因 Lombok 未运行而无法编译。
10. **指标链路断言**：`allFiveEventTypesRoundTrip` 发送 5 类事件后断言 `hmdp.mq.send{status=SEND_OK}` 至少增长 5；不再只靠“脚本能识别缺失”。
11. **证据留存**：`run-m1-it.ps1` 成功后自动把 Surefire 日志复制到 `docs/evidence/m1-it-*.log`。
12. **IT 消费线程参数**：rocketmq-spring 2.2.3 用 `consumeThreadNumber` 同时设置消费线程 min/max；只设 `consumeThreadMax=1` 会触发 `consumeThreadMin (20) is larger than consumeThreadMax (1)`，消费者直接启动失败。已改为 `consumeThreadNumber=1`，原始客户端同步设置 min/max。
13. **测试 Topic 预热**：IT 静态初始化时通过 `DefaultMQAdminExt` 预建测试 Topic（含 DLQ），避免消费者先于 Topic 创建而错过首条消息。
14. **测试库隔离旧任务**：`SeckillOrderTimeoutTask` 增加 `hmdp.seckill.timeout-task.enabled` 开关，IT 中关闭，避免 `hmdp_it` 缺少 `tb_voucher_order` 时产生错误日志。

## 4. 沙箱内验证

| 验证 | 结果 |
| --- | --- |
| JDK 11 `mvn clean test`（干净副本） | 33 run / 0 fail / 2 skipped |
| JDK 25 `mvn clean test`（干净副本） | 33 run / 0 fail / 2 skipped，验证 `annotationProcessorPaths + -proc:full` 生效 |
| `mvn -DskipTests compile` | BUILD SUCCESS |
| `OutboxPublisherRetryTest` | 4 项：失败退避、成功置 1、超限置 2、无锁不执行 |
| `AbstractEventConsumerTest` | 3 项：重复跳过、首次处理、失败重投 |
| `MessageProducerTest` | 4 项：OK / Broker 拒绝 / 超时未知 / 延迟发送 |
| IT 启用验证 | 未设置 `RUN_MQ_IT` 时 1 skipped 且不启动容器；`RUN_MQ_IT=true mvn test -Dtest=MqReliabilityIT` 会真正进入测试，因沙箱无 Docker 在容器初始化阶段失败（非 0 用例静默通过） |
| 健康脚本 fail-closed | 指向不可达 BaseUrl：默认 exit 1（6 项 FAIL）；`-AllowMissingMetrics` 时 exit 0 并打印“该结果不作为 G1-A/G1-B 的指标证据” |
| 脚本语法 | `check-mq-health.ps1`、`run-m1-it.ps1`、`start-hmdp.ps1` 通过 PS 7 解析与 PS 5.1 兼容规则；全部脚本带 UTF-8 BOM |

## 5. 真机执行（G1-A）

```powershell
cd "D:\BaiduNetdiskDownload\资料\hm-dianping"

# 1. 重新编译并启动（自动建表）
powershell -ExecutionPolicy Bypass -File ".\start-hmdp.ps1" -Rebuild

# 2. 跑 5 个集成用例（默认复用本机 MySQL/Redis，不需要 Docker）
powershell -ExecutionPolicy Bypass -File ".\scripts\run-m1-it.ps1"

# 3. 指标检查（M1 阶段没有业务消费者，需显式放行缺失指标）
powershell -ExecutionPolicy Bypass -File ".\scripts\check-mq-health.ps1" -AllowMissingMetrics
```

说明：`run-m1-it.ps1` 默认从 `%USERPROFILE%\.hmdp\hmdp.env` 读取数据库账号，使用 `hmdp_it` 库（自动创建）与 Redis DB 15，避免 Docker 版本兼容问题；需要容器模式时加 `-UseTestcontainers`。预期输出 `用例：run=5 failures=0 errors=0 skipped=0` 与 `M1 IT 通过：5/5`，成功后日志自动复制到 `docs/evidence/`。

如果本机不想用 Docker 跑 MySQL/Redis，可改用本机服务（需先建 `hmdp_it` 库）：

```powershell
$env:IT_USE_LOCAL_INFRA = "true"
$env:IT_DB_URL = "jdbc:mysql://127.0.0.1:3306/hmdp_it?useSSL=false&serverTimezone=UTC&allowPublicKeyRetrieval=true&characterEncoding=utf8"
$env:IT_DB_USER = "root"
$env:IT_DB_PASSWORD = "你的密码"
$env:IT_REDIS_HOST = "127.0.0.1"
$env:IT_REDIS_PORT = "6379"
```

## 6. 变更清单

新增：`mq/producer/EventSender`、`docs/decisions/M1-decisions.md`、`scripts/check-mq-health.ps1`、`MqReliabilityIT`、`OutboxPublisherRetryTest`。
修改：`OutboxPublisher`（锁续租、批量/TTL）、`RedisMutex`（renew）、`MqMetrics`（availability）、`MqBacklogTask`（单例、PreDestroy）、`DeadLetterService`（测试组白名单、最近 N 条扫描）、`MqReliabilityIT`（5 用例、隔离组、双运行模式）、`project-plan.md`（G1-A/G1-B）、`M1-execution-report.md`、`start-hmdp.ps1`（管理接口提示）。

## 7. 已知边界

1. **G1-B 不属于 M1**：五类业务事件的生产/消费分别落在 M2、M5、M6；指标中的堆积/死信在 M1 阶段天然没有业务消费者，`check-mq-health.ps1` 默认会 FAIL，这是 fail-closed 的预期。
2. **真实断 Broker 的 outbox 补发**：单测覆盖了重试状态机；真实故障演练放在 M7 F 系列，避免在 M1 反复停本机 Broker 影响其他验证。
3. **Testcontainers 与本机服务二选一**：两种模式都已实现，但都依赖真实 RocketMQ。Testcontainers 1.19.8 与 Docker Desktop 29 存在兼容问题（npipe 返回 400），因此 `run-m1-it.ps1` 默认走本机 MySQL/Redis（`hmdp_it` + Redis DB 15）；需要容器模式时加 `-UseTestcontainers`，或升级 Testcontainers/设置正确的 `DOCKER_HOST`。
4. **管理接口默认关闭**：需要在 `%USERPROFILE%\.hmdp\hmdp.env` 配置 `ADMIN_TOKEN` 并重启，才能调用 `/admin/**`。
