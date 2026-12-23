# M0 执行报告

> 计划：`docs/project-plan.md` 第 2 节
> 决策：`docs/decisions/M0-decisions.md`
> 执行：2026-11-04 起，2026-11-11 真机冷启动通过

## 1. 结论

M0 的 10 项任务全部完成，**Gate G0 已于 2026-11-11 通过**。`scripts/verify-m0.ps1` 11 项检查全部 PASS：

- Docker 可用、三个容器运行、RocketMQ Broker 已注册、Qdrant `/collections` 200
- Java `/actuator/health` = UP、Python `/health` = ok
- traceId 经 `Nginx → Java` 写入日志、Python 日志可查同一 traceId
- 仓库无明文密码/私钥/API Key
- 8080/8081/8090/9876/10911/6333 六个端口均按约定监听

Windows 冷启动一次跑通：`start-hmdp.ps1` 依次完成基础设施、MySQL/Redis、classpath 重生成、javac 编译、JWT 密钥、Java、Python venv 与依赖、Nginx 重载。

## 2. 任务状态

| 编号 | 状态 | 说明 |
| --- | --- | --- |
| M0-01 | ☑ | `pom.xml` 新增 rocketmq-spring-boot-starter 2.2.3、webflux、validation、actuator、testcontainers；真机 javac 编译通过，classpath 清单已包含新依赖；`/actuator/**` 已从登录拦截器放行。 |
| M0-02 | ☑ | `application.yaml` 全部外部化；`StartupConfigValidator` 与 `DbPing` 分别在启动前校验配置与数据库连接；`config/hmdp.env.example` 为空值模板。 |
| M0-03 | ☑ | Compose + `broker.conf` + 启停/验证脚本；Docker Broker 启动成功并注册到 NameServer；`RocketMqSmokeTest` 真实收发通过。 |
| M0-04 | ☑ | Qdrant 容器启动、`/collections` 200；集合创建后重启进程仍存在。 |
| M0-05 | ☑ | 决策：先用 `MemorySaver`；`CHECKPOINT_BACKEND=memory`；决策记录与设计文档附录 F 已回填。 |
| M0-06 | ☑ | `agent/` 骨架、`pyproject.toml`、`/health`、structlog；真机 Python 3.13 venv 创建并安装全部依赖，服务启动成功；pytest 4 项通过。 |
| M0-07 | ☑ | `start-hmdp.ps1` v2 冷启动成功：env 自动生成、Maven 自动发现、密钥生成、Java/Python/Nginx 顺序拉起、日志路径明确。 |
| M0-08 | ☑ | Nginx `map` + `proxy_set_header`/`add_header`、Java `TraceIdFilter`、Python `TraceIdMiddleware`；`verify-m0` 已验证同一 traceId 贯穿 Nginx、Java 日志与 Python 日志。 |
| M0-09 | ☑ | 已删除仓库内 `keys/*.pem` 与含明文的 `application.yaml.bak-*`；JWT 密钥生成到用户目录；上传目录改为 `IMAGE_UPLOAD_DIR`；密钥扫描通过。 |
| M0-10 | ☑ | JUnit 5 + Testcontainers 基类、`reset.sql`、pytest 目录；外部依赖测试默认跳过，`mvn test` 空跑可过。 |

## 3. 验收证据

| 验证 | 方式 | 结果 |
| --- | --- | --- |
| Java 编译 | 沙箱 `mvn compile` + 真机 `javac` | 79 个源文件编译通过 |
| 单元测试 | `mvn test -Dtest=TraceIdFilterTest` | Tests run: 2, Failures: 0 |
| 整体测试 | `mvn test` | 4 run / 0 fail / 2 skipped（外部依赖用例按设计跳过） |
| Python 测试 | `pytest` | 4 passed |
| RocketMQ 收发 | `RocketMqSmokeTest`（真实 5.3.1 Broker） | 1 test passed，客户端 5.0.0 与 broker 5.3.1 兼容 |
| Qdrant 持久化 | 创建集合 → 重启 → GET | 重启后仍 200 |
| Python 服务 | uvicorn 实跑 + 带 `X-Trace-Id` 请求 | 200，响应头与 JSON 日志 traceId 一致 |
| JWT 密钥 | `KeyGen` | 生成 2048 位 RSA 私钥/公钥 |
| 冷启动 | `start-hmdp.ps1 -Rebuild` | 8 个步骤全部完成 |
| G0 自检 | `scripts/verify-m0.ps1` | 11 项全部 PASS |
| 密钥扫描 | 仓库全文扫描 | 无明文数据库密码、私钥、API Key |
| 上传目录 | `IMAGE_UPLOAD_DIR` = `nginx/html/hmdp/imgs`，Nginx 静态根为 `html/hmdp` | 目录存在且映射一致，可通过 `/imgs/...` 访问 |

## 4. 真机联调中修复的问题（M8 环境重建时可直接复用）

1. **PowerShell 5.1 编码**：UTF-8 无 BOM 的中文脚本会被按 GBK 解码，导致括号被吞；所有 `.ps1` 统一加 BOM。
2. **原生 stderr 误判**：`$ErrorActionPreference=Stop` 下 `docker info`、`javac`、`pip` 的 stderr 会被当异常；统一用 `Invoke-NativeCommand` 并显式检查退出码。
3. **RocketMQ Broker 启动**：配置挂载到镜像自带的 `rocketmq-5.3.1/conf/broker.conf`，Windows named volume 需要 `user: "0:0"`，否则 store 目录权限不足导致 exit 255。
4. **javac 参数文件**：`@sources.txt` 不能使用 ASCII 编码（中文路径变 `??`），且反斜杠会被当转义；改为 UTF-8 无 BOM + 正斜杠。
5. **Maven 发现**：PATH 无 mvn 时优先使用 IDEA 自带 Maven，其次自动下载 3.9.9 到 `%USERPROFILE%\.hmdp\tools`。
6. **Python 版本**：`py -3.11` 不存在时安全回退到 `-3.13/-3.12/-3`，并校验 ≥3.11。
7. **数据库密码**：新增 `DbPing` 预检，密码错误 1 秒内失败，不再等 Hikari 90 秒。
8. **Nginx traceId**：`map $http_x_trace_id` + `proxy_set_header` + `proxy_hide_header` + `add_header`，已合并进本机 `nginx.conf`（备份 `nginx.conf.bak-20261111`）。

## 5. 变更清单

新增 Java：`config/TraceIdFilter`、`config/UploadProperties`、`config/StartupConfigValidator`、`tools/KeyGen`、`tools/DbPing`。
修改 Java：`config/JwtConfig`（外部密钥）、`config/MvcConfig`（放行 `/actuator/**`、`/error`）、`controller/UploadController`（配置目录）、`utils/SystemConstants`（移除写死路径）。
新增资源：`logback-spring.xml`、`docker-compose.infra.yml`、`infra/rocketmq/broker.conf`、`infra/nginx/hmdp-trace.conf`、`config/hmdp.env.example`、`scripts/*.ps1`。
新增测试：`TraceIdFilterTest`、`RocketMqSmokeTest`、`support/IntegrationTestBase`、`testdata/reset.sql`、`agent/tests/test_health.py`。
删除：`src/main/resources/keys/jwt_private.pem`、`jwt_public.pem`、`application.yaml.bak-20260910`。
Python：`agent/app/{main,config}.py`、`agent/app/observability/logging.py`、`agent/pyproject.toml`、`agent/.venv`（本地生成，不入库）。
本机 Nginx：`conf/nginx.conf` 增加 traceId 透传，备份为 `conf/nginx.conf.bak-20261111`。

## 6. 当前环境与常用命令

- 密钥：`%USERPROFILE%\.hmdp\keys`；配置：`%USERPROFILE%\.hmdp\hmdp.env`；日志：`target\logs`
- 一键启动：`powershell -ExecutionPolicy Bypass -File .\start-hmdp.ps1`
- 重新编译：`.\start-hmdp.ps1 -Rebuild`
- G0 自检：`powershell -ExecutionPolicy Bypass -File .\scripts\verify-m0.ps1`
- 基础设施：`scripts\start-infra.ps1` / `scripts\stop-infra.ps1` / `scripts\verify-infra.ps1`

## 7. 注意事项

1. **旧 token 全部失效**：JWT 密钥已从仓库移除，重新生成后需重新登录。
2. **密码变更**：修改 `%USERPROFILE%\.hmdp\hmdp.env` 的 `DB_PASSWORD`，或 `start-hmdp.ps1 -DbPassword "***"`。
3. **Nginx 配置在仓库外**：换机器时需要重新合并 `infra\nginx\hmdp-trace.conf`。
4. **健康检查依赖外部服务**：`/actuator/health` 聚合 MySQL 与 Redis，任一不可用即 DOWN，这是预期行为。
5. **RocketMQ 客户端版本**：starter 2.2.3 传递 `rocketmq-client 5.0.0`，与 broker 5.3.1 的 remoting 协议已验证兼容。
