# M6 执行报告：记忆与写操作（含 G1-B 收尾）

> 计划：`docs/project-plan.md` 第 8 节；决策：`docs/decisions/M6-decisions.md`
> 日期：2026-12-16
> 状态：**G6 与 G1-B 正式通过，M6 关闭，允许进入 M7**。真机 `scripts/verify-m6.ps1`（真实 DeepSeek `llm=real` + 真实 RocketMQ + MySQL 8.0 + Redis + Qdrant）**PASS=27 / FAIL=0 / SKIP=0**；Java **138 run / 0 fail / 2 skip**；Python **96 passed**。

## 1. 完成概览

| 任务 | 状态 | 产出与验证 |
| --- | --- | --- |
| M6-01 行为事件生产 | ☑ 真机通过 | `UserBehaviorEvent`、`UserBehaviorPublisher`；五类行为埋点（店铺详情浏览、博客点赞/收藏、领券、秒杀下单），异步发送不阻塞主流程，过滤手机号/PII |
| M6-02 画像消费者 | ☑ 真机通过 | `BehaviorConsumer`（组 `hmdp-profile-consumer`）+ `UserPreferenceService.applyBehavior`；同事务消费幂等、权重累加归一化、失效 Redis 缓存、增量更新 `shop:heat:{typeId}` |
| M6-03 衰减与冲突 | ☑ 真机通过 | `UserPreferenceDecayTask`（`lock:profile:decay` 分布式锁）+ 30 天半衰期衰减公式 + 低于 `0.05` 阈值清理 + `weight × sourceWeight × freshness` 排序与显式冲突处理；管理端 `POST /admin/agent/profile/decay` |
| M6-04 画像读取与注入 | ☑ 真机通过 | `UserPreferenceService.getProfile`（Top 8、Redis 5 分钟缓存、命中/未命中可观测计数）、`PUT /internal/agent/profile`（`tools:profile`）；Python `load_context` PII 剥离 + 推荐重排加权 + `update_preference` 工具 |
| M6-05 领券工具 | ☑ 真机通过 | Python `claim_voucher`（`requires_confirm=True`，`Idempotency-Key=actionId`，不重试）+ `voucher_result` 卡片 + 重复领取/类型不符替代建议 |
| M6-06 秒杀工具 | ☑ 真机通过 | Python `seckill_voucher`（兼容 Java 202 Accepted，不重试）+ `get_order_result` + `order_status` 卡片 + 前端 500ms 自动轮询至终态 |
| M6-07 确认与恢复 | ☑ 真机通过 | LangGraph `prepare_write → confirm_write(interrupt()) → execute_write / answer_rejected`、`Command(resume=...)`；Java `PendingActionService`（120s 过期 410、单次消费 409、跨用户/会话 403、Redis 故障 503 fail-closed）；仅 `approved=true` 签发 `tools:write` |
| M6-08 配额与限流 | ☑ 真机通过 | `AgentQuotaService`：20 条/分钟、200k token/日（自然日 key 自动重置）、单会话并发 1（Lua 比较删除释放）；写操作 `failClosed=true`；新增 `GET /agent/quota` |
| M6-09 审计补全 & G1-B | ☑ 真机通过 | `V9__m6_memory_audit_write.sql`（`tb_agent_tool_audit` 补 `confirmed_at`/`is_write` + 新增 `tb_agent_write_audit`）；`AuditConsumer`（组 `hmdp-audit-consumer`）；`AuditRetentionTask` 90 天保留；`GET /admin/agent-audit/writes` & `/trace/{traceId}` |
| M6-10 完整聊天页 | ☑ 真机部署 | `frontend/hmdp/chat.html`（同步部署到 `nginx-1.18.0/html/hmdp/chat.html`）：五类结构化卡片、120s 倒计时确认卡片、`AbortController` 停止生成、安全 Markdown 子集、赞/踩反馈（`POST /agent/feedback`）、历史会话与偏好抽屉、320px 移动端适配 |
| M6-11 隐私接口 | ☑ 真机通过 | `GET/DELETE /agent/preferences`、`DELETE /agent/sessions/{sessionId}`；同步调 Python `DELETE /internal/sessions/{userId}/{sessionId}/checkpoint` 清理 `MemorySaver`，落库写审计 |

## 2. 验证结果

### 2.1 编译、单测与迁移

| 检查项 | 结果 | 证据 |
| --- | --- | --- |
| Java 全量单测（`mvn -B -o test`） | **138 run / 0 fail / 0 error / 2 skip**（新增 17 项 M6 单测） | `docs/evidence/m6-mvn-test-20261216.log` |
| Python 全量单测（`pytest -q`） | **96 passed / 0 failed**（新增 8 项 M6 单测） | `docs/evidence/m6-pytest-20261216.log` |
| Java 离线编译（`start-hmdp.ps1 -Rebuild`） | **237 个主源码文件编译通过**（含 `-parameters` 与 Lombok） | 本机执行 |
| 真机 MySQL V9 迁移 | `V9__m6_memory_audit_write.sql` 在本地 MySQL 8.0 (`hmpd`) 迁移完成 | `target/logs/hmdp-stdout.log` |

### 2.2 真机踩坑与两轮验收复盘

1. **宿主机端口异常（Windows Hyper-V / WinNAT 动态保留端口）**
   - **现象**：`netstat -ano` 查不到任何进程占用 8081，但 Spring Boot 启动报 `Port 8081 was already in use`。
   - **根因**：启动 Docker Desktop 后，Windows WinNAT 动态保留了 `7998–8097` 端口段（同时覆盖 `8080/8081/8090`），普通进程无法绑定。
   - **修复**：在 `start-hmdp.ps1` 增加 `Test-PortExcludedByWinNat` 预检与 `-JavaPort`/`-AgentPort` 参数（真机验收在 `18081`/`18090` 完成；管理员运行 `net stop winnat ; net start winnat` 可立即释放 `8080/8081/8090`）。

2. **首轮真机验收（`m6-verify-20261216-102436.log`）：`PASS=26 / FAIL=1`**
   - **现象**：领券确认执行成功并返回 `voucher_result` 卡片，但按 `/agent/chat/resume` 返回的 `resumeTraceId` 查 `/admin/agent-audit/trace/{resumeTraceId}` 得到 `toolAudits=0, writeAudits=0`。
   - **根因**：Python `_tool_context(state, config)` 直接从 `state["trace_id"]` 取值；当图在 `interrupt()` 挂起并在 `/v1/chat/resume` 恢复时，`state["trace_id"]` 仍是**挂起前第一轮对话的旧 traceId**，导致 `POST /internal/agent/vouchers/{id}/claim` 携带了旧 traceId，进而 `tb_agent_tool_audit` 与 `tb_agent_write_audit`（被 upsert 覆盖）全部落在了旧 traceId 下。
   - **修复**：`ChatService.stream/resume` 在 `config["configurable"]["trace_id"]` 中注入当前请求的 `trace_id`，`_tool_context` 优先读取 `config["configurable"]["trace_id"]` 并补齐单测断言 `write_calls[0][1]["trace_id"] == "tr-claim-2"`。

3. **第二轮真机验收（`m6-verify-20261216-102703.log`）：`PASS=27 / FAIL=0 / SKIP=0`（G6 + G1-B 正式通过）**
   - `llm=real`（真实 DeepSeek）+ 真实 RocketMQ + MySQL 8.0 + Redis + Qdrant 全链路通过：
     - 浏览店铺 1 → `BehaviorConsumer` 异步消费写入标签 `人均100以内:0.2000, 大关:0.2000, 美食:0.2000`；
     - 显式表达“我不吃辣，记住我喜欢咖啡” → `EXPLICIT` 优先级最高；推荐输出 `shop_list` 卡片；画像缓存 `cacheHits=1` 可观测；衰减任务 `scanned=5`；
     - 领券 `interrupt()` → `need_confirm(120s)` → 跨用户 403 → 合法确认执行返回 `voucher_result` 卡片 → 重复确认 409 → 过期 `actionId` 410 → `GET /admin/agent-audit/trace/{traceId}` 完整还原 `toolAudits=1, writeAudits=1`；
     - 拒绝确认不执行写操作，`write_audit` 记录 `approved=0`；
     - 秒杀确认恢复完成并输出 `order_status` 卡片；
     - 每日 token 配额累计 `774/200000`，第 21 次请求触发 HTTP 429 限流；
     - 反馈落库、删除会话（同步清理 Python checkpoint，删后再查 403）、清空偏好（标签数归 0）全部通过。

## 3. 代码落点清单

- **数据库迁移**：`src/main/resources/db/migration/V9__m6_memory_audit_write.sql`
- **Java 画像与行为**：`profile/UserBehaviorPublisher.java`、`profile/UserPreferenceService.java`、`profile/UserPreferenceDecayTask.java`、`profile/AdminProfileController.java`、`mq/event/payload/UserBehaviorEvent.java`、`mq/consumer/BehaviorConsumer.java`
- **Java 确认、配额、隐私与审计**：`agent/AgentQuotaService.java`、`agent/PendingActionService.java`、`agent/AgentActionException.java`、`agent/AgentQuotaExceededException.java`、`agent/AgentChatController.java`、`agent/AgentSessionService.java`、`agent/bff/AgentBffService.java`、`mq/consumer/AuditConsumer.java`、`internal/audit/AuditRetentionTask.java`、`internal/audit/AgentAuditService.java`、`internal/audit/AgentAuditInterceptor.java`、`internal/audit/AdminAgentAuditController.java`
- **Python Agent**：`agent/app/domain.py`、`clients/java_client.py`、`clients/llm.py`、`tools/registry.py`、`graph/state.py`、`graph/nodes.py`、`graph/build.py`、`graph/prompts.py`、`services/chat_service.py`、`api/chat.py`、`api/internal.py`、`api/schemas.py`
- **前端与运维**：`frontend/hmdp/chat.html`、`infra/nginx/hmdp-agent-sse.conf`、`scripts/apply-m4-nginx.ps1`、`start-hmdp.ps1`、`scripts/verify-m6.ps1`
- **单测**：`UserPreferenceServiceTest`、`AgentQuotaServiceTest`、`PendingActionServiceTest`、`M6ConsumersTest`、`agent/tests/test_m6_write_and_memory.py`、`agent/tests/test_api_chat.py`
