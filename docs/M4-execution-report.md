# M4 执行报告：Agent 基础服务

> 计划：`docs/project-plan.md` 第 6 节；决策：`docs/decisions/M4-decisions.md`
> 日期：2026-11-23
> 状态：**G4 通过**。Mock/真实 DeepSeek 均 17/17；20 条回归 20/20，工具成功率 1.0，首字 P95=492ms

## 1. 完成概览

| 任务 | 状态 | 产出 |
| --- | --- | --- |
| M4-01 Python 骨架 | ☑ 真机通过 | `api/graph/tools/clients/services/security` 目录、FastAPI 路由、`/health` 依赖状态 |
| M4-02 配置与密钥 | ☑ 真机通过 | pydantic-settings、real 缺 Key 启动报错、HMAC 密钥缺失 fail-closed |
| M4-03 日志与 trace | ☑ 真机通过 | 沿用 structlog + X-Trace-Id；工具/模型/节点日志带 traceId |
| M4-04 Java 客户端 | ☑ 真机通过 | httpx、300ms/1.5s、读重试 1 次、工具级熔断、错误映射 |
| M4-05 LLM 客户端 | ☑ 真机通过 | ChatOpenAI + DeepSeek、超时重试、JSON 解析、token 统计 |
| M4-06 Mock 模式 | ☑ 真机通过 | 无 Key 跑通意图/规划/回答，规则确定性 |
| M4-07 图状态 | ☑ 真机通过 | AgentState + add_messages、MemorySaver |
| M4-08 意图路由 | ☑ 真机通过 | 结构化输出 + 关键词兜底 + OUT_OF_SCOPE |
| M4-09 规划执行 | ☑ 真机通过 | 白名单、参数校验、并行、单工具超时、最多 6 次 |
| M4-10 反思预算 | ☑ 真机通过 | 空结果重试、8 步/6 工具/4 LLM/20s 硬预算 |
| M4-11 生成防护 | ☑ 真机通过 | 流式 compose、PII 掩码、长度截断、降级回答 |
| M4-12 三个读工具 | ☑ 真机通过 | search_shops / get_shop_detail / list_vouchers + 4KB 裁剪 |
| M4-13 BFF 对话 | ☑ 真机通过 | `/agent/chat` SSE、meta、限流、委托令牌、503 探活 |
| M4-14 会话存储 | ☑ 真机通过 | V7 DDL、归属校验、历史消息、落库 |
| M4-15 聊天页 | ☑ 真机通过 | `chat.html`、流式渲染、错误重试、320px 适配、入口按钮 |
| M4-16 20 条回归 | ☑ 真机通过 | `run-m4-regression.ps1`；20/20、工具成功率 1.0、首字 P95=492ms |

沙箱验证：Python **42 项通过**；Java **108 项通过，0 失败，2 跳过**。

## 2. 代码落点

**Python（`agent/app`）**

- `main.py`：FastAPI、路由、异常映射、`/health`。
- `config.py`：环境变量、real/mock 校验、预算参数。
- `api/chat.py`、`api/internal.py`、`api/schemas.py`：SSE 入口、内部健康、请求模型。
- `security/hmac.py`：时间窗 + nonce 防重放。
- `clients/java_client.py`：内部 API 客户端、熔断、错误映射。
- `clients/llm.py`：DeepSeek 与 Mock provider、JSON 解析、规则兜底。
- `graph/state.py`、`build.py`、`nodes.py`、`guards.py`、`prompts.py`：图、节点、防护、提示词。
- `tools/registry.py`：工具白名单、Pydantic Schema、4KB 裁剪。
- `services/chat_service.py`、`events.py`：图执行 → SSE 事件队列。

**Java**

- `agent/AgentChatController.java`：`/agent/chat` SSE、会话/历史、限流、去重、探活。
- `agent/AgentSessionService.java`：会话归属、历史、消息落库。
- `agent/bff/AgentBffService.java`：新增 `isHealthy()` 探活。
- `entity/AgentSession.java`、`AgentMessage.java`、对应 Mapper。
- `src/main/resources/db/migration/V7__m4_agent_session.sql`。
- `config/WebExceptionAdvice.java`：403/429/503/400 映射。

**前端与部署**

- `frontend/hmdp/chat.html`、`shop-detail.html` 的“问助手”入口。
- `infra/nginx/hmdp-agent-sse.conf`、`scripts/apply-m4-nginx.ps1`。

## 3. 接口

**Java BFF（用户 JWT）**

- `POST /agent/chat`：body `{sessionId?, message, location?, clientMessageId?}`；返回 `text/event-stream`。
- `GET /agent/sessions`：当前用户最近 50 个会话。
- `GET /agent/sessions/{sessionId}/messages?limit=100`：历史消息；越权 403。
- `POST /agent/chat/resume`：M4 返回 501。

**Python（内网 HMAC）**

- `POST /v1/chat/stream`：请求体含 `userId/sessionId/message/traceId/location/clientMessageId/delegationToken`。
- `POST /v1/chat/resume`、`POST /internal/rag/*`：501。
- `GET /health`、`GET /internal/health`：依赖状态。

**SSE 事件**：`meta`（BFF 生成）、`delta`、`tool_start`、`tool_end`、`card`/`sources`（透传预留）、`done`、`error`。

## 4. 图与预算

```text
guard_input → load_context → route_intent
   ├─ 闲聊/越界/知识(RAG未接)/订单 → answer_direct → END
   └─ 推荐/搜索/详情/券 → plan → execute_tools → grade
          ├─ 结果为空且预算允许 → plan（最多 2 次）
          └─ 充分/预算用尽 → compose → END
```

- `step_count` 只统计 plan+execute，8 步上限允许 3 次工具循环。
- 工具最多 6 次；LLM 最多 4 次；整条流 20 秒（API 层截止时间）。
- 空结果最多重试 2 次；超限用已有结果生成部分回答。
- 输出 PII（手机号/身份证/邮箱）掩码，长度超过 2000 字截断。

## 5. 验证

### 5.1 沙箱已执行

```bash
cd agent && pytest -q          # 42 passed
mvn test                       # 108 run / 0 fail / 2 skip
```

Python 覆盖：HMAC 签名/重放/时间窗、配置校验、规则路由与计划、PII/注入防护、工具白名单与 4KB 裁剪、Java 客户端成功/403/5xx 重试/超时/熔断、图的有工具/越界/空结果重试/预算耗尽/墙钟超时/多轮、SSE 接口签名/重放/参数错误/501。

Java 覆盖：会话创建、归属 403、消息落库、历史、BFF 探活、既有 M0–M3 测试。

### 5.2 真机 G4 证据

2026-11-24 16:05 真实 DeepSeek 模式：**PASS=17 / FAIL=0**，日志 `docs/evidence/m4-verify-real-20261124-160515.log`。
2026-11-23 17:19 Mock 模式：**PASS=17 / FAIL=0**，日志 `docs/evidence/m4-verify-mock-20261123-171950.log`。

两种模式均覆盖：未登录 401、SSE `meta/tool_start/tool_end/delta/done`、会话创建与历史（user+assistant 落库）、跨用户 403、越界问题不调用工具、聊天页 200。真实模式首次运行失败，根因是 BFF 把工具读超时 1.5s 当成 SSE `responseTimeout`，已修复为跟随 `chatTimeoutSeconds`。

```powershell
cd "D:\BaiduNetdiskDownload\资料\hm-dianping"
powershell -ExecutionPolicy Bypass -File .\scripts\apply-m4-nginx.ps1
powershell -ExecutionPolicy Bypass -File .\start-hmdp.ps1 -Rebuild
powershell -ExecutionPolicy Bypass -File .\scripts\verify-m4.ps1 -ExpectLlmMode mock `
  2>&1 | Tee-Object -FilePath docs\evidence\m4-verify-mock-$(Get-Date -Format yyyyMMdd-HHmmss).log
```

真机命令：先 `apply-m4-nginx.ps1`，再 `start-hmdp.ps1 -Rebuild`；真实模式需在 `%USERPROFILE%\.hmdp\hmdp.env` 配置 `DEEPSEEK_API_KEY`。

20 条回归（2026-11-24 16:47）：

- 结果：**20/20 通过，工具调用 25/25 成功，工具成功率 1.0，首字 P95=492ms**。
- 报告：`docs/evidence/m4-regression-20261124-164721.json`。
- 首字口径：首个 `delta` 内容片段（含由工具结果生成的确定性 grounding 开场），不是模型首 token；纯模型首 token 在 1.0–3.8 秒波动。

```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\run-m4-regression.ps1
```

### 5.3 G4 对照（当前）

| G4 要求 | 状态 |
| --- | --- |
| Mock 与真实 DeepSeek 都能跑通完整对话 | ✅ 两种模式真机均 17/17 |
| 20 条回归意图/工具达到预期 | ✅ 20/20，工具成功率 1.0 |
| 回答可追溯到工具结果，没查到不编造 | ✅ 两种模式真机含工具事件；q02/q20 空结果未编造 |
| 用户只能访问自己的会话 | ✅ 两种模式真机跨用户 403、历史隔离 |
| 图执行受预算约束，失控场景能停止 | ✅ 单测覆盖墙钟/空结果/预算（真机不单独构造） |

**结论：G4 通过，M4 关闭，允许进入 M5。**

## 6. 已知边界与风险

1. **首字口径**：492ms 是首个 delta（含 grounding 开场）；纯模型首 token 仍受 DeepSeek 网络影响，约 1–3.8s。面试时要主动说明这个定义，不能把 492ms 说成模型 TTFT。
2. **只读工具**：RAG 与写操作/确认流在 M5/M6；`KNOWLEDGE`/`ORDER` 意图暂给出边界说明。
3. **`radiusKm` 未接**：M3 `shops/search` 未实现该参数。
4. **限流 fail-open**：Redis 故障时放行，M6-08 改统一配额。
6. **HMAC nonce 进程内**：多实例需换 Redis（M7）。
7. **Nginx 需执行部署脚本**：否则 SSE 会被缓冲，表现为一次性输出。
