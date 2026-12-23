# M0 实施决策记录

> 对应计划：`docs/project-plan.md` 第 2 节；对应设计回填：`docs/backend-agent-design.md` 附录 F。
> 记录日期：2026-11-04。

## D-M0-01 配置外部化与优先级

**背景**：原 `application.yaml` 含明文数据库密码，JWT 密钥随仓库分发，上传目录写死在 `SystemConstants`。

**决策**：配置分层为“进程环境变量 > `%USERPROFILE%\.hmdp\hmdp.env` > `application.yaml` 默认值”。本地 env 文件由 `scripts/init-env.ps1` 从 `config/hmdp.env.example` 生成，不入库；仓库只保留空值模板。

**代价**：首次启动必须提供 `DB_PASSWORD`（脚本会询问一次），否则 `StartupConfigValidator` 直接失败；这比“启动后 500”更早暴露问题。

**切换条件**：接入 CI 或多机部署时，改为由部署平台注入环境变量，不再使用本地 env 文件。

## D-M0-02 JWT 密钥外置

**背景**：`src/main/resources/keys/*.pem` 已提交到 git，私钥等同泄露。

**决策**：移除仓库内密钥；`JwtConfig` 从 `JWT_PRIVATE_KEY_PATH` / `JWT_PUBLIC_KEY_PATH` 读取（默认 `%USERPROFILE%\.hmdp\keys`），首次启动由 `com.hmdp.tools.KeyGen` 生成 RSA 2048（PKCS#8/X.509 Base64）。

**代价**：已有 access/refresh token 全部失效，用户需重新登录；换机器需要重新生成或拷贝密钥。

**切换条件**：生产环境改为 KMS/密钥管理服务签发，密钥不落本地磁盘。

## D-M0-03 LangGraph Checkpointer 先用 MemorySaver

**背景**：设计文档 E-03 指出官方 Redis checkpointer 需要 Redis 8 或 Redis Stack，而本机业务 Redis 为 6379。

**决策**：M0–M4 使用 `MemorySaver`，`CHECKPOINT_BACKEND=memory`。不额外起 `redis-stack`（6380）。

**代价**：进程重启后会话状态丢失；多实例无法共享。演示场景可接受，历史消息仍从 MySQL 读取。

**切换条件**：需要跨重启恢复、或 BFF 多实例部署时，启动 6380 的 `redis-stack`，把 `CHECKPOINT_BACKEND` 改为 `redis` 并配置 `CHECKPOINT_REDIS_URL`。

## D-M0-04 traceId 统一规则

**决策**：header 固定 `X-Trace-Id`，合法值 8–64 位 `[A-Za-z0-9._-]`，非法值直接丢弃重新生成。Nginx 用 `$request_id` 兜底，Java `TraceIdFilter` 再兜底，Python 同样校验。Java 日志模板 `[%X{traceId:-}]`，Python 用 structlog contextvars。

**代价**：每次请求多一次 UUID 生成（仅缺失时）；`TraceIdFilter` 在 DEBUG 级别记录一行请求开始日志。

**理由**：三处各自兜底，任何一跳缺 header 都不会导致链路断裂。

## D-M0-05 上传目录改配置

**决策**：删除 `SystemConstants.IMAGE_UPLOAD_DIR`，改为 `hmdp.upload.image-dir`（`IMAGE_UPLOAD_DIR`），默认 `D:/BaiduNetdiskDownload/nginx-1.18.0/html/hmdp/imgs`。

**代价**：换机器需改 env；目录不存在时启动只告警不阻断（上传时才失败）。

## D-M0-06 基础设施端口与 brokerIP1

**决策**：Compose 只暴露 9876、10909、10911、6333、6334；不使用 8080/8081；Broker 设 `brokerIP1=127.0.0.1`，容器内通过 `NAMESRV_ADDR=rocketmq-namesrv:9876` 发现 NameServer；不启用 Proxy。

**理由**：宿主机 Java 客户端必须拿到可直连的 broker 地址；Proxy 会额外占用端口并与计划表约定冲突。

## D-M0-07 测试默认跳过外部依赖

**决策**：`*IT.java` 由 surefire 默认排除；`IntegrationTestBase` 需要 `RUN_IT=true`；`RocketMqSmokeTest` 需要 `-Dmq.it=true`；Spring 上下文测试需要 `RUN_SPRING_CONTEXT=true`。

**理由**：`mvn test` 在没有 Docker/MySQL 的机器上也能通过，集成验证用显式开关，避免“测试依赖环境”导致构建红。
