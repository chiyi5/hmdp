# M6 决策记录（记忆与写操作）

日期：2026-12-16
范围：M6-01 ~ M6-11 + G1-B 收尾（`USER_BEHAVIOR` / `AGENT_AUDIT`）

## D-M6-01 写操作双重防线：LangGraph `interrupt()` + 委托令牌 Scope 隔离

- `/agent/chat` 仅签发 `tools:read + tools:profile` 委托令牌，**绝不签发 `tools:write`**。
- Python 侧 `ToolRegistry.schemas(include_writes=False)` 不向规划器暴露 `claim_voucher` / `seckill_voucher`，且 `ToolRegistry.execute()` 对 `requires_confirm=True` 工具一律返回 `NEED_CONFIRM`。
- 写操作必须经过 `prepare_write → confirm_write(interrupt)` 挂起；前端点击确认后调用 `POST /agent/chat/resume`，Java BFF 经 `PendingActionService` 校验 `actionId` 归属、未过期、单次有效后，**仅在 `approved=true` 时签发 `tools:write`**；`approved=false` 仍只签发 `tools:read`。

**Why**：仅靠提示词或单侧状态机无法防止模型/提示注入越权写库；在 Java 委托令牌密码学层面隔离 `tools:write`，即使 Python 侧逻辑被绕过，未经 BFF 确认也无法调用 Java 写接口。
**How to apply**：任何新增写工具都必须标记 `requires_confirm=True` 并要求 Java 侧 `@RequireScope(SCOPE_WRITE)`，且只能通过 `/agent/chat/resume` 触发。

## D-M6-02 `need_confirm` 由 `ChatService` 在图挂起后统一发送，不在节点内重复发送

LangGraph 0.2.60 在 `Command(resume=...)` 恢复时会从 `confirm_write` 节点顶部重新执行直至 `interrupt()` 返回恢复值。若在 `interrupt()` 之前直接通过 `sink.emit("need_confirm", ...)` 发送事件，恢复时会二次推送确认卡片。因此改为在 `ChatService._drive_graph` 中通过 `aget_state(config).tasks[*].interrupts` 检测挂起态，统一发一次 `need_confirm` 并以 `finishReason="need_confirm"` 结束首轮流。

**Why**：避免前端在确认后又弹出第二张确认卡片，保证 `need_confirm` 与 `done` 协议严格单次。
**How to apply**：任何依赖 LangGraph `interrupt()` 的节点内部只做纯状态计算与 `interrupt(payload)`，副作用事件（SSE/外部调用）放到恢复后或 `ChatService` 层统一发射。

## D-M6-03 `actionId` 单次有效、2 分钟过期与 `Idempotency-Key` 联动

- BFF 拦截 Python 发出的 `need_confirm` 事件后，在 Redis 写入 `agent:confirm:{actionId}`（TTL = `expiresIn`，默认 120s），绑定 `userId + sessionId + tool + summary`。
- `/agent/chat/resume` 消费 `actionId` 时先检查 `agent:confirm:used:{actionId}`（已用返回 `409 ACTION_CONFLICT`），再检查 pending key（缺失返回 `410 ACTION_EXPIRED`），校验 `userId` 与 `sessionId`（不匹配返回 `403 FORBIDDEN`），通过 `SETNX` 原子占位 `used` key（TTL 24h）并删除 pending key。
- 恢复执行时，Python 将同一个 `actionId` 作为 Java 写接口的 `Idempotency-Key` 并附带 `X-Action-Confirmed-At`，确保即便网络抖动或并发竞态也只产生一次领券/秒杀副作用。

**Why**：BFF 守住归属与单次消费，Java 写接口守住业务幂等，两层互为兜底。
**How to apply**：前端点击“确认”后立即禁用按钮，遇到 409 提示“请勿重复确认”，遇到 410 提示“已过期，请重新发起”。

## D-M6-04 行为画像异步弱可靠发送 + 权重归一化 + 30 天半衰期衰减

- 五类行为（店铺浏览 `VIEW=0.2`、博客点赞 `LIKE=0.5`、博客收藏 `FAVORITE=0.8`、领券 `CLAIM=1.0`、下单 `ORDER=1.5`）通过 `UserBehaviorPublisher` 异步发往 `hmdp-user-behavior`，失败只打 debug 日志，不阻塞主流程。
- `BehaviorConsumer`（消费组 `hmdp-profile-consumer`）继承 `AbstractEventConsumer`，同事务 `tb_message_consume_log` 去重，保证重复消息不重复加权；累加权重超过 1.0 时按用户最大权重等比归一化至 `(0, 1.0000]`；事务提交后失效 Redis 缓存 `agent:profile:{userId}` 并增量更新 `shop:heat:{typeId}` ZSet。
- 读取 Top 8 时按 `weight × sourceWeight(EXPLICIT=1.0 / STRONG=0.8 / WEAK=0.3) × freshness(30 天半衰期)` 排序，过滤低于 `0.05` 的低权重标签；显式表达“不吃辣”屏蔽弱行为辣类标签；标签脱敏过滤手机号/纯数字串，绝不写入 PII。
- 每日定时任务 `UserPreferenceDecayTask` 抢 `lock:profile:decay` 分布式锁，按 30 天半衰期衰减并物理清理低于阈值标签。

**Why**：行为埋点追求零主流程损耗，画像追求“明确表达优先于弱行为”且长期不过期污染推荐。
**How to apply**：测试与运维可通过 `POST /admin/agent/profile/decay?daysOffset=...` 触发验证，读取走 5 分钟 Redis 缓存并记录 `hmdp.agent.profile.cache` 命中/未命中指标。

## D-M6-05 配额、限流与写操作 Fail-Closed

- `AgentQuotaService` 统一维护三道闸门：每用户 20 条/分钟（`agent:chat:rate:{userId}:{minute}`）、每日 200,000 token（`agent:quota:{userId}:{yyyyMMdd}`，26 小时 TTL 按天自动重置）、单会话并发 1（`agent:session:lock:{sessionId}` + Lua 比较删除释放）。
- 读对话（`/agent/chat`）在 Redis 故障时记录告警后降级放行；写操作恢复（`/agent/chat/resume`）在 Redis 故障时按 **fail-closed** 直接返回 HTTP 503，拒绝执行任何写操作。

**Why**：读操作可用性优先，写操作安全性优先；配额或确认态存储不可用时绝不能盲目放行领券/秒杀。
**How to apply**：所有修改业务状态的 BFF 入口都必须以 `failClosed=true` 调用 `AgentQuotaService` 与 `PendingActionService`。

## D-M6-06 审计补全与 G1-B 五类业务事件闭环

- `V9__m6_memory_audit_write.sql` 为 `tb_agent_tool_audit` 增加 `confirmed_at` 与 `is_write`，并新增独立写操作审计表 `tb_agent_write_audit`（含 `approved`、`confirmed_at`、`summary`、`result_code`、`latency_ms`）。
- 新增 `AuditConsumer`（消费组 `hmdp-audit-consumer`）消费 `hmdp-agent-audit` 主题，幂等归档写操作审计并输出 `hmdp.agent.audit.consumed` 指标。至此 M1 规划的五类业务事件（秒杀订单、订单超时、内容变更、用户行为、Agent 审计）全部实现真实生产与消费闭环，G1-B 满足验收条件。
- 新增 `AuditRetentionTask` 每日清理超过 90 天的审计记录；管理端提供 `GET /admin/agent-audit/trace/{traceId}` 与 `/writes` 还原“谁、何时、确认了什么、结果如何”。

**Why**：拒绝操作（`approved=false`）不会触发内部写接口，必须由 BFF 侧记录确认/拒绝审计，才能让每次决策都可按 `traceId` 或 `actionId` 完整回溯。
**How to apply**：隐私清理（删除会话、清空偏好）同样写入两张审计表并发布 `AGENT_AUDIT` 事件。

## D-M6-07 隐私删除同步清理 Python Checkpointer

- `DELETE /agent/sessions/{sessionId}` 在 Java 侧事务删除 `tb_agent_message`、`tb_agent_feedback`、`tb_agent_session` 并清理会话并发锁后，通过 HMAC 签名调用 Python `DELETE /internal/sessions/{userId}/{sessionId}/checkpoint`，调用 `MemorySaver.adelete_thread(f"{userId}:{sessionId}")` 同步清理图状态。
- `DELETE /agent/preferences` 清空 `tb_user_preference` 并同步失效 Redis 缓存 `agent:profile:{userId}`。

**Why**：若只删 MySQL 不清 checkpointer，同一 `sessionId` 下残留的挂起 `interrupt()` 或短期记忆仍可被误恢复。
**How to apply**：未来将 `MemorySaver` 升级为 Redis Stack checkpointer 时，沿用同一 `delete_checkpoint` 接口清理对应 thread key。
