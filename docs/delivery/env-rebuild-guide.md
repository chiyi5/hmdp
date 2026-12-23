# M8-04 城觅（hm-dianping）干净环境重建与运维排障指南

> 对应计划：`docs/project-plan.md` §10（M8-04）
> 适用场景：在一台**全新的 Windows 10/11 机器**上，从零克隆仓库到跑通「RocketMQ 异步秒杀 + LangGraph Agent & Qdrant RAG + 前端聊天页」全链路。
> 自动化校验脚本：`scripts/verify-clean-rebuild.ps1`（用独立空库 `hmdp_clean_verify` 验证从零导库 → V1–V10 迁移 → 全栈健康与核心链路）。

---

## 1. 前置软件清单与版本要求

| 软件 | 推荐版本 | 必需 | 用途与安装注意 |
| :--- | :--- | :---: | :--- |
| **JDK** | JDK 8 / 11 / 17 / 25（本机已验证 JDK 11 与 JDK 25） | ✅ | 源码目标 Java 8；若使用 JDK 23+，`pom.xml` 已配置 `annotationProcessorPaths` 与 `-proc:full`，`start-hmdp.ps1` 使用 `javac -parameters` |
| **Maven** | 3.9.x | ✅ | PATH 无 `mvn` 时，`start-hmdp.ps1` 会优先发现 IDEA 内置 Maven，或自动下载 3.9.9 到 `%USERPROFILE%\.hmdp\tools` |
| **Python** | 3.11 / 3.12 / 3.13（推荐 3.11+） | ✅ | 安装时勾选 **Add python.exe to PATH**；`start-hmdp.ps1` 自动在 `agent\.venv` 创建虚拟环境 |
| **MySQL** | MySQL 8.0（服务名 `MySQL80`） | ✅ | 默认端口 `3306`，库名 `hmpd`，字符集 `utf8mb4` |
| **Redis** | Redis 3.x / 5.x / 7.x（Windows 服务 `Redis`） | ✅ | 默认端口 `6379`，提供 `redis-cli.exe` |
| **Docker Desktop** | 最新版（WSL2 后端） | ✅ | 一键编排 RocketMQ 5.3.1 与 Qdrant 1.12.4 |
| **Nginx** | 1.18.0（黑马点评前端包自带） | ✅ | 托管静态前端页面并反代 `/api` 与 SSE 流；通过 `NGINX_HOME` 指定路径（默认 `D:\BaiduNetdiskDownload\nginx-1.18.0`） |

硬件建议：内存 ≥ 16 GB（RocketMQ ~1.5GB + Qdrant ~0.5GB + Java ~1GB + Python ~0.5GB + MySQL/Redis ~0.5GB），空闲磁盘 ≥ 10 GB。

---

## 2. 端口总览与冲突检查

| 端口 | 服务 | 监听范围 | 冲突与注意事项 |
| :--- | :--- | :--- | :--- |
| `8080` | Nginx（静态前端 + `/api` 反代） | 本机 | **勿启用 RocketMQ 5.x Proxy**（Proxy 默认抢占 8080/8081） |
| `8081` | Java Spring Boot（业务 API + BFF + 内部工具） | 本机 | 支持 `-JavaPort 18081` 切换（规避 WinNAT 保留端口） |
| `8090` | Python FastAPI + LangGraph Agent | **仅 `127.0.0.1`** | 严禁对外暴露；支持 `-AgentPort 18090` 切换 |
| `3306` | MySQL 8.0 | 本机 | 业务库 `hmpd`；集成测试隔离库 `hmdp_it` |
| `6379` | Redis | 本机 | 业务缓存/库存/限流/确认态/HMAC Nonce；IT 使用 DB 15 |
| `9876` | RocketMQ NameServer | Docker 映射 | 4.x remoting 协议 |
| `10911` / `10909` | RocketMQ Broker（主 / HA） | Docker 映射 | `broker.conf` 已固定 `brokerIP1=127.0.0.1` |
| `6333` / `6334` | Qdrant（HTTP / gRPC） | Docker 映射 | 持久化卷挂载至 Docker volume |
| `6380`（可选） | Redis Stack（Checkpointer） | 可选 | 当前默认 `CHECKPOINT_BACKEND=memory`；多实例部署时再启用 |

启动前可先检查端口是否被 Windows Hyper-V / WinNAT 动态保留：
```powershell
netsh interface ipv4 show excludedportrange protocol=tcp
```
若 `8080` / `8081` / `8090` 落在排除区间内，参见第 8 节故障排查 #1。

---

## 3. 从零重建 7 步操作手册

### 第 1 步：准备基础数据库（导入 `hmdp.sql`）

1. 确保 Windows 服务 `MySQL80` 与 `Redis` 处于 `Running` 状态。
2. 创建数据库 `hmpd` 并导入原黑马点评基础表与初始数据（注意：MySQL 8.0 默认开启 `NO_ZERO_DATE`，导入含 `'0000-00-00 00:00:00'` 默认值的旧 SQL 时须在当前会话关闭严格模式）：

```powershell
# 登录 MySQL 创建库并导入基础数据（请将 <YOUR_PASSWORD> 替换为实际 root 密码）
$env:MYSQL_PWD = "<YOUR_PASSWORD>"
mysql -h 127.0.0.1 -u root -e "CREATE DATABASE IF NOT EXISTS hmpd DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;"
mysql -h 127.0.0.1 -u root --default-character-set=utf8mb4 --init-command="SET SESSION sql_mode='';" hmpd < src\main\resources\db\hmdp.sql
```

> **版本化增量迁移（`V1`–`V10`）无需手工执行**：Java 服务启动时由 `DbMigrationRunner` 自动按自然版本号顺序（`V1` → `V2` → … → `V10`）幂等执行并登记至 `tb_schema_version`：
> - `V1__m1_message_infra.sql`：`tb_message_consume_log`、`tb_outbox`、`tb_mq_admin_audit`
> - `V2__m2_seckill_tables.sql`：`tb_seckill_request`、`tb_reconcile_log`
> - `V3__m2_seckill_voucher_initial_stock.sql`：`tb_seckill_voucher.initial_stock`
> - `V4__m2_order_constraints.sql` & `V5__m2_order_constraints_repair.sql`：`request_id`、`active_flag` 生成列与唯一索引
> - `V6__m3_agent_trust.sql`：`tb_user_voucher`、`tb_user_preference`、`tb_agent_tool_audit`
> - `V7__m4_agent_session.sql`：`tb_agent_session`、`tb_agent_message`
> - `V8__m5_rag.sql`：`tb_rag_document`、`tb_rag_faq`（含 10 条初始 FAQ）
> - `V9__m6_memory_audit_write.sql`：`tb_agent_write_audit`、`tb_agent_feedback` 与审计字段扩展
> - `V10__m7_performance_indexes.sql`：商铺/优惠券/博客热路径复合索引
>
> 若历史库已有重复活跃订单，先执行 `docs/sql/m2-dedup-voucher-order.sql` 去重后再启动。

---

### 第 2 步：初始化环境变量与 RSA 双密钥（不入库）

```powershell
# 从 config/hmdp.env.example 生成 %USERPROFILE%\.hmdp\hmdp.env（自动创建 ~/.hmdp/keys）
powershell -ExecutionPolicy Bypass -File .\scripts\init-env.ps1 -DbPassword "<YOUR_PASSWORD>"
```

打开 `%USERPROFILE%\.hmdp\hmdp.env` 核对关键变量（配置优先级：**进程环境变量 > `~/.hmdp/hmdp.env` > `application.yaml` 默认值**）：

| 变量 | 必填 | 说明 |
| :--- | :---: | :--- |
| `DB_PASSWORD` | ✅ | MySQL 密码，缺失时 `DbPing` 1 秒内直接报错 |
| `AGENT_INTERNAL_TOKEN` | 自动生成 | Java BFF ↔ Python HMAC 共享密钥；留空时 `start-hmdp.ps1` 自动生成写入 |
| `JWT_PRIVATE_KEY_PATH` / `PUBLIC_KEY_PATH` | 自动生成 | 用户 JWT RS256 密钥对，首次启动由 `com.hmdp.tools.KeyGen` 生成 |
| `AGENT_DELEGATION_PRIVATE_KEY_PATH` / `PUBLIC_KEY_PATH` | 自动生成 | 委托令牌独立 RSA 密钥对，与用户 JWT 密码学隔离 |
| `LLM_MODE` / `DEEPSEEK_API_KEY` | 可选 | 不填 Key 时自动以 `LLM_MODE=mock` 启动，**无 API Key 也能跑通全链路**；填入 Key 并设 `LLM_MODE=real` 即切真实 DeepSeek |
| `DASHSCOPE_API_KEY` | 可选 | 不填时 `EMBEDDING_MODE=auto` 降级为确定性哈希向量；填入后切通义 `text-embedding-v3` + `gte-rerank` |
| `ADMIN_TOKEN` | 建议填写 | 留空时 `/admin/**` 管理接口按 **fail-closed 403** 关闭；触发 RAG 重建、审计查询或运行验收脚本时需填写随机长串 |
| `HMAC_NONCE_REDIS_URL` | 推荐 | 设为 `redis://127.0.0.1:6379/0` 开启多实例 Redis 防重放 |
| `IMAGE_UPLOAD_DIR` | 核对 | 指向实际 Nginx 的 `html/hmdp/imgs`（换机器时同步修改） |

---

### 第 3 步：启动 Docker 基础设施（RocketMQ + Qdrant）

```powershell
# 启动 RocketMQ NameServer(9876) + Broker(10911/10909) + Qdrant(6333/6334)
powershell -ExecutionPolicy Bypass -File .\scripts\start-infra.ps1

# 验证 Broker 注册与 Qdrant 就绪
powershell -ExecutionPolicy Bypass -File .\scripts\verify-infra.ps1
```

---

### 第 4 步：部署前端页面与 Nginx 配置

若新机器解压了原黑马点评 `nginx-1.18.0.zip`（如放到 `D:\nginx-1.18.0`），先设 `$env:NGINX_HOME = "D:\nginx-1.18.0"`，再执行：

```powershell
# 1) 同步改造后的 shop-detail.html、chat.html 到 html/hmdp，并自动在 nginx.conf 注入 SSE 关闭缓冲配置 + nginx -t 校验
powershell -ExecutionPolicy Bypass -File .\scripts\apply-m4-nginx.ps1

# 2) 按需将 infra/nginx/hmdp-trace.conf 合并到 nginx.conf（使 Nginx 入口自动生成/透传 X-Trace-Id）
```

> 关键要求：`/api/agent/chat` 与 `/api/voucher-order/stream/` 必须配置 `proxy_buffering off;` 与 `proxy_cache off;`，否则浏览器会等整段对话结束才一次性收到全部内容。

---

### 第 5 步：一键编译并拉起全栈服务

```powershell
# 首次或 pom.xml 变更后必须加 -Rebuild（自动生成 target/run-classpath.txt、javac 编译、生成两套 RSA 密钥、创建 Python venv 与安装依赖、拉起 Java/Python/Nginx）
powershell -ExecutionPolicy Bypass -File .\start-hmdp.ps1 -Rebuild
```

若本机使用默认 `JdkHome` 路径不同，请将 `start-hmdp.ps1` 顶部的 `$JdkHome` 修改为本机 JDK 路径（或用 `mvn -DskipTests compile` 配合运行）。

---

### 第 6 步：初始化 RAG 索引与健康自检

```powershell
# 1) 基础环境与 traceId 连通性验收（G0）
powershell -ExecutionPolicy Bypass -File .\scripts\verify-m0.ps1

# 2) 触发首次 RAG 全量重建（需在 hmdp.env 配置 ADMIN_TOKEN）
powershell -ExecutionPolicy Bypass -File .\scripts\rebuild-rag.ps1

# 3) 重置演示数据并自动演练 1 轮（或 -Repeat 3 演练 3 轮）
powershell -ExecutionPolicy Bypass -File .\scripts\run-demo-m8.ps1 -Repeat 1
```

---

### 第 7 步：运行全量单测与加固套件（可选复现 M7 全部证据）

```powershell
# Java 全量单测（155 项，含 JaCoCo 覆盖率报告）
mvn -B test

# Python 全量单测（115 项，含 pytest-cov）
cd agent; .\.venv\Scripts\python.exe -m pytest -q --cov=app; cd ..

# 一键全组件集成测试 / F1-F10 故障演练 / 安全自查 / 观测看板
powershell -ExecutionPolicy Bypass -File .\scripts\run-m7-it.ps1
powershell -ExecutionPolicy Bypass -File .\scripts\fault-m7-suite.ps1
powershell -ExecutionPolicy Bypass -File .\scripts\security-audit-m7.ps1
powershell -ExecutionPolicy Bypass -File .\scripts\check-observability.ps1
```

---

## 4. 干净环境自动化校验命令

运行以下命令会在 MySQL 中创建一个隔离的临时库 `hmdp_clean_verify`，从零导入 `hmdp.sql`、按顺序跑完 `V1`–`V10` 全部迁移脚本校验表与索引、检查环境变量模板/密钥/Nginx/Qdrant/RocketMQ/Java/Python 并跑通核心读写链路，结束后自动删除临时库（不污染主业务库 `hmpd`）：

```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\verify-clean-rebuild.ps1
```

---

## 5. 常见故障排查手册（M0–M7 真机踩坑全收录）

| # | 典型报错 / 现象 | 根因 | 1 分钟解决命令 / 方案 |
| :--- | :--- | :--- | :--- |
| **1** | `Port 8081 was already in use`，但 `netstat -ano` 查不到任何进程 | Docker Desktop / Hyper-V 触发 Windows WinNAT 动态保留 `7998-8097` 端口段 | 临时：`.\start-hmdp.ps1 -JavaPort 18081 -AgentPort 18090 -SkipNginx`；<br>永久（管理员 PowerShell）：`net stop winnat ; net start winnat` |
| **2** | 导入 `hmdp.sql` 或跑 `V3`/`V4` 报错 `Invalid default value for 'begin_time'` | MySQL 8.0 默认开启 `NO_ZERO_DATE`，拒绝 `'0000-00-00 00:00:00'` | 导入时加 `--init-command="SET SESSION sql_mode='';"`；`DbMigrationRunner` 已自动在迁移会话执行 `SET SESSION sql_mode=''` |
| **3** | `RAG stats points=-1` 或 Qdrant 重建报 `502 Bad Gateway` | Windows 系统代理（Clash/V2Ray 等）劫持了 `127.0.0.1` 回环流量 | Python 客户端已全部设置 `trust_env=False`；命令行 `curl` 测试时加 `--noproxy '*'`，或确保代理绕过 `127.0.0.1;localhost` |
| **4** | RocketMQ Broker 容器反复重启 `exit 255` | Windows named volume 挂载到容器内 `store` 目录权限不足 | `docker-compose.infra.yml` 已配置 `user: "0:0"`；若异常执行 `docker compose -f docker-compose.infra.yml down -v` 重建卷 |
| **5** | Java 启动报错 `NoClassDefFoundError` | `pom.xml` 新增了依赖但未刷新 `target/run-classpath.txt` | 运行 `.\start-hmdp.ps1 -Rebuild` 或 `mvn dependency:build-classpath -Dmdep.outputFile=target/run-classpath.txt` |
| **6** | Spring MVC 报 `Name for argument of type [...] not specified` | `javac` 编译漏传 `-parameters` 参数 | `start-hmdp.ps1` 与 `pom.xml` 已统一启用 `-parameters`；确保通过 `start-hmdp.ps1 -Rebuild` 编译 |
| **7** | JDK 25 下 `mvn test` 报 Lombok 找不到 getter/setter 或 JaCoCo 崩溃 | JDK 23+ 默认关闭注解处理；JaCoCo < 0.8.14 不支持 JDK 25 | `pom.xml` 已内置 JDK 23+ profile（`-proc:full`）并升级 JaCoCo 至 `0.8.14` 且 `destFile` 固定在 `${java.io.tmpdir}` 避开中文路径 |
| **8** | PowerShell 5.1 执行 `.ps1` 脚本报中文语法错或括号不匹配 | PowerShell 5.1 对 UTF-8 无 BOM 文件按 GBK 解析 | 仓库所有 `.ps1` 均须保存为 **UTF-8 with BOM** |
| **9** | 前端聊天页回答“卡住好几秒然后一次性弹出” | Nginx 对 `/api/agent/chat` 未关闭 `proxy_buffering` | 执行 `.\scripts\apply-m4-nginx.ps1` 并确保 `nginx -s reload` 生效 |
| **10** | `/admin/**` 接口全部返回 `403` | `ADMIN_TOKEN` 未配置（安全默认 fail-closed） | 在 `%USERPROFILE%\.hmdp\hmdp.env` 配置 `ADMIN_TOKEN=<随机串>` 后重启 Java |
| **11** | Testcontainers 跑 `MqReliabilityIT` 报错 `npipe 400` | Testcontainers 1.19.8 与新版 Docker Desktop 29 命名管道不兼容 | 直接运行 `.\scripts\run-m1-it.ps1`（默认复用本机 MySQL `hmdp_it` 隔离库 + Redis DB 15 + 真实 RocketMQ） |
| **12** | 首次登录旧 Token 全部失效 | 换机器或清理 `~/.hmdp/keys` 后重新生成了 RSA 密钥对 | 预期行为，在登录页重新获取验证码登录即可 |
