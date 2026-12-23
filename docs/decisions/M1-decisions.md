# M1 实施决策记录

> 对应计划：`docs/project-plan.md` 第 3 节；执行记录：`docs/M1-execution-report.md`。
> 记录日期：2026-11-23。

## D-M1-01 建表在启动时执行，不引入 Flyway

**背景**：M1 需要 `tb_message_consume_log`、`tb_outbox`、`tb_mq_admin_audit` 三张表；项目此前没有迁移框架。

**决策**：`DbMigrationRunner` 在单例初始化阶段执行 `db/migration/V1__m1_message_infra.sql`，脚本全部 `CREATE TABLE IF NOT EXISTS`，可用 `hmdp.db.auto-migrate=false` 关闭。

**代价**：启动用户需要 DDL 权限；版本演进仍靠手工编号脚本，没有版本表与回滚。

**切换条件**：M7 或上线前引入 Flyway/Liquibase，把 V1 注册为基线。

## D-M1-02 管理接口 fail-closed

**背景**：死信查询与重放是高危操作，演示项目没有角色体系。

**决策**：`/admin/**` 由 `AdminAuthInterceptor` 校验 `X-Admin-Token`；未配置 `ADMIN_TOKEN` 时一律 403，而不是“默认开放”。比较使用 `MessageDigest.isEqual`。

**代价**：默认状态下管理接口不可用，需要显式配置环境变量并重启。

**理由**：管理接口漏配时应当“打不开”，而不是“谁都能删/重放”。

## D-M1-03 outbox 只用于允许延迟的事件

**决策**：内容变更、画像、审计等“必须最终送达但可延迟”的事件走 `OutboxService`；秒杀订单走 `MessageProducer` 直发 + 请求状态机，不经过 outbox。

**理由**：秒杀要求低延迟与“结果未知”语义，outbox 的轮询延迟（默认 5 秒）不可接受；反过来，outbox 的可靠补偿适合索引/画像这类可重放事件。混用会让秒杀链路多一层不必要的延迟。

**代价**：两条发送路径需要分别维护；面试时要能解释边界。

## D-M1-04 发送 UNKNOWN 不直接补偿

**决策**：只有 `SEND_OK` 视为成功；`MQBrokerException`/消息过大视为 `SEND_FAILED`；连接中断、超时、刷盘超时视为 `SEND_UNKNOWN`。UNKNOWN 不触发库存回补等反向操作，只能靠业务幂等或结果查询收敛。

**理由**：UNKNOWN 时消息可能已经入队，直接补偿会造成双扣/双发。M2 的发送未知核查任务会基于 `requestId` 查询订单是否存在来收敛状态。

## D-M1-05 幂等日志与业务写同事务

**决策**：`AbstractEventConsumer` 用 `TransactionTemplate` 包裹 `tryInsert + handle`。重复键直接返回成功，不执行业务。

**理由**：日志先提交业务回滚 → 丢消息；业务先提交日志回滚 → 重复消费。只有同事务才能得到“处理效果恰好一次”。

**代价**：业务处理必须能在数据库事务内完成；外部调用（HTTP、Redis）不能放在事务提交前，M2 用 `afterCommit` 处理。

## D-M1-06 G1 拆分为 G1-A（通道）与 G1-B（业务事件）

**背景**：G1 原文第一条“五类事件可正常收发”和 M1-08 的“停掉消费者观察堆积”在 M1 阶段物理上无法满足：五类事件的生产方/消费方分别在 M2、M5、M6，M1 只建通道。严格按原文，G1 永远签不了，M2 永远开不了。

**决策**：

- **G1-A 通道门禁（M1 签字）**：信封/命名/三态发送/同事务幂等/outbox/死信重放/发送指标，用单测 + `MqReliabilityIT` 的对应用例证明。
- **G1-B 业务事件门禁（随 M2/M5/M6 验收）**：五类事件由真实业务生产与消费；停消费者观察堆积；各消费组死信数与业务错误率吻合。由相关模块分别提供证据，全部完成后签字。

**理由**：门禁要证明的是“这一阶段交付的能力”，而不是“整个系统上线”。拆分后每个 Gate 都有可执行、可复现的证据来源。

**同步动作**：`project-plan.md` 的 Gate G1 已改为 G1-A / G1-B 两段。

## D-M1-07 集成测试使用隔离消费组与双运行模式

**决策**：

- 测试消费组统一 `hmdp-it-*`，`DeadLetterService` 对生产组白名单 + `hmdp-it-*` 前缀放行；不得复用 `hmdp-audit-consumer` 等真实组，避免测试消息被 M6 的真实消费者吃掉。
- IT 默认用 `scripts/run-m1-it.ps1` 执行：从 `%USERPROFILE%\.hmdp\hmdp.env` 读取账号，复用本机 MySQL（`hmdp_it`，自动建库）与 Redis（DB 15），避免 Docker Desktop 29 与 Testcontainers 1.19 的 npipe 兼容问题；设置 `-UseTestcontainers` 才启动容器。
- 启用方式是**操作系统环境变量** `$env:RUN_MQ_IT="true"`，不是 `-DRUN_MQ_IT=true`（JUnit 5 的 `@EnabledIfEnvironmentVariable` 只读环境变量）。统一用 `scripts/run-m1-it.ps1` 执行，它会设置环境变量并解析 Surefire 输出，用例数不是 5 就直接失败，杜绝“0 用例假绿灯”。

**代价**：测试组会在 Broker 上留下消费组与重试主题，需要定期清理；演示环境可接受。

## D-M1-08 outbox 锁 TTL 与退避

**决策**：批量默认 20、单条发送超时 3 秒，最坏 60 秒；锁 TTL 120 秒，并在每发送 `TTL/3` 后续租，续租失败立即停止本轮。退避 `base * 2^(retry-1)`，上限 600 秒，8 次后置失败。

**理由**：原方案批量 100 + TTL 30 秒，在 Broker 不可用时最坏 300 秒，锁会在最需要互斥的时候过期。续租比单纯放大 TTL 更能覆盖长尾。

**代价**：每次批量多一次 Redis 往返（每 40 秒一次，可忽略）。

## D-M1-09 指标缺失必须可区分

**决策**：除 `hmdp.mq.backlog` 与 `hmdp.mq.dlq.messages` 外，额外输出 `hmdp.mq.metrics.available{group}`（1/0）。`check-mq-health.ps1` 先看 available：缺失或为 0 默认 FAIL，只有显式 `-AllowMissingMetrics` 才降级为 WARN。

**理由**：原脚本把异常统一 `return 0`，指标不存在也打印 PASS，属于 fail-open；告警脚本 fail-open 比没有告警更危险。

**代价**：M1 阶段（消费者尚未上线）默认会 FAIL，需要在 G1-A 阶段显式加 `-AllowMissingMetrics`；G1-B 阶段必须去掉该参数。脚本在放行时会明确打印“该结果不作为 G1-A/G1-B 的指标证据”。

## D-M1-10 Maven 编译入口显式开启注解处理

**背景**：JDK 23 起 javac 默认不再自动发现 classpath 上的注解处理器。`start-hmdp.ps1` 的 javac 参数有 `-proc:full`，所以 `-Rebuild` 能过；但 `pom.xml` 没有配置 maven-compiler-plugin，`mvn test` 在 JDK 25 上出现上百个 Lombok 成员缺失错误，测试入口实际不可用。

**决策**：

- `maven-compiler-plugin` 增加 `annotationProcessorPaths`（Lombok `${lombok.version}`），让处理器明确出现在 processor path；
- 通过 `jdk23-annotation-processing` profile 在 JDK ≥ 23 时追加 `-proc:full`。不在全局写死该参数，因为 JDK 8/11 不识别 `-proc:full`。

**验证**：在干净副本上分别用 JDK 11 与 JDK 25 执行 `mvn clean test`，均为 33 run / 0 fail。真机 `mvn -v` 可用 `scripts/run-m1-it.ps1` 头部输出确认。

**同步动作**：`pom.xml` 已更新；`run-m1-it.ps1` 先打印 Maven/Java 版本，成功后把日志复制到 `docs/evidence/`。

## D-M1-11 指标观测量以 IT 断言为准

**背景**：M1 阶段没有业务生产者，运行中的应用不会产生 `hmdp.mq.send` 指标。仅靠“脚本能识别缺失”只能证明脚本 fail-closed，不能证明指标链路可用。

**决策**：`MqReliabilityIT.allFiveEventTypesRoundTrip` 在发送 5 类事件后断言 `hmdp.mq.send{status=SEND_OK}` 计数至少增长 5；这样指标链路有真机证据。`-AllowMissingMetrics` 只用于 M1-A 阶段检查脚本自身行为，不作为指标证据。

**代价**：IT 必须能访问 `/actuator` 对应的 MeterRegistry（Spring 上下文自带），不额外增加外部依赖。
