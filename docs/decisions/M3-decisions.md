# M3 实施决策记录

> 对应计划：`docs/project-plan.md` 第 5 节；执行记录：`docs/M3-execution-report.md`。
> 记录日期：2026-11-23。

## D-M3-01 委托令牌使用独立 RSA 密钥对

**决策**：新增 `agent_delegation_private.pem` / `agent_delegation_public.pem`，由 `KeyGen` 与 `start-hmdp.ps1` 生成；委托令牌只由这套密钥签发和校验，用户 access token 仍用原 JWT 密钥对。

**代价**：多一对密钥、两个配置项与一次启动前生成动作（缺失时启动给出明确报错）。

**理由**：用户令牌生命周期 15 分钟到 7 天、权限大；一旦用户密钥泄露，不能顺带伪造服务间委托令牌。独立密钥把两类凭证的泄露面隔开，且校验器天然不能混用（单测覆盖）。

## D-M3-02 令牌带 typ=delegation，并支持 jti 撤销

**决策**：claims 增加 `typ=delegation`；`jti` 写入 Redis 黑名单 `agent:delegation:blacklist:{jti}`，TTL 到令牌过期为止。`AgentBffService` 在 SSE 连接结束（完成/错误/取消）时撤销当前令牌。

**理由**：只校验 aud 不足以阻止“另一种 5 分钟令牌”被误用；`typ` 是低成本的类型隔离。jti 撤销让 5 分钟窗口内也能止损，而不是等自然过期。

**代价**：内部鉴权多一次 Redis 查询；Redis 不可用时按 fail-closed 返回 503，而不是放行。

## D-M3-03 scope 用注解声明，未标注一律拒绝

**决策**：控制器方法标 `@RequireScope("tools:read"/"tools:write")`，`ScopeAuthInterceptor` 校验；方法或类都没有注解时返回 403。

**理由**：新增接口忘记授权比“忘记拒绝”更危险。fail-closed 让遗漏表现为测试失败，而不是线上越权。

## D-M3-04 内部响应统一字符串 code，业务拒绝用 HTTP 200

**决策**：响应体固定 `{code, message, data, traceId}`，`code` 使用设计文档 5.4 的字符串错误码；成功为 `OK`。HTTP 状态只表达传输/鉴权语义，202 表示“已受理”；库存不足、重复领取等业务拒绝返回 HTTP 200 + 明确 code。

**理由**：Python 需要区分“可重试故障（503/504）”与“业务结果（库存不足）”；如果都用 4xx/5xx，模型层很容易把业务拒绝当成故障重试。响应头 `X-Internal-Code` 与 body 一致，供审计与脚本读取。

**代价**：与设计文档 5.2 原先的数字 `code: 202` 不一致，已回写设计文档。

## D-M3-05 普通券领取新增 tb_user_voucher，不复用秒杀订单表

**决策**：新增 `tb_user_voucher`，唯一键 `user_id + voucher_id`，状态 `1已领取/2已使用/3已过期`。`tb_voucher.type=0` 为普通券，`type=1` 为秒杀券；普通领取接口拒绝秒杀券，提示走秒杀。

**理由**：`tb_voucher_order` 的语义是“秒杀订单”，带 `request_id`、`active_flag`、支付状态与取消状态；把普通领取塞进去会污染 M2 已验收的唯一索引与状态机。独立表让两种业务各自演进。

**代价/边界**：本演示的 `tb_voucher` 没有库存列，M3 的领取只记录“一次有效领取”，不做库存扣减；库存与核销留给 M6-05 的券工具与支付范围。设计文档已补充表结构与语义。

## D-M3-06 幂等映射存 Redis，数据库唯一键兜底

**决策**：`agent:idem:{tool}:{userId}:{idempotencyKey}` 先写 `PROCESSING`（60 秒锁），完成后写最终响应（24 小时）。同一 key 直接回放；并发同 key 返回 `ACTION_CONFLICT`。Redis 不可用时写操作 fail-closed 返回 503。

**理由**：模型可能重复调用写工具，请求层的 key 是唯一能关联“这是同一次用户动作”的信息。Redis 提供快速回放，但正确性不依赖它：领券有 `uk_user_voucher`，秒杀有请求状态机与 reqmap。

**代价**：Redis 故障时写操作不可用；这是刻意选择，避免重复副作用。

## D-M3-07 内部秒杀按用户维度限流

**决策**：内部 `/seckill/{id}` 调用 `seckillVoucher(voucherId, "agent-user-"+userId, userId)`，把限流 key 从 IP 换成用户标识。

**理由**：Agent 调用都来自 Java/Python 的本机回环地址，如果继续按 IP 限流，所有用户会共享 2 次/秒的桶，演示时必然互相挤掉。用户级限流也更符合 M6-08 的配额模型。

**代价**：通过 Agent 的秒杀流量不占 IP 桶，需要 M6-08 的用户级配额补齐整体防刷。

## D-M3-08 审计同步落库、异步发事件

**决策**：`AgentAuditInterceptor` 在请求结束后同步 insert `tb_agent_tool_audit`，再 `sendAsync` 发送 `AGENT_AUDIT/TOOL_CALL` 事件。落库或发 MQ 失败都只记日志，不影响业务响应。

**理由**：表是“每次调用都有记录”的事实来源；事件用于后续观测与画像，允许丢失（与设计文档 3.2 的语义一致）。审计在 scope 校验之前注册，越权被拒的调用也留痕。

**参数处理**：存的是脱敏摘要（token/password/phone/idempotency 等键替换为 `***`），不是原文；写操作额外存 `action_id`（Idempotency-Key）。

## D-M3-09 BFF → Python 使用 HMAC 签名，不发送共享密钥

**决策**：请求头 `X-Internal-Timestamp`、`X-Internal-Nonce`、`X-Internal-Signature`；签名算法 `HMAC-SHA256(secret, METHOD\nPATH\ntimestamp\nnonce\nsha256Hex(body))`。`AGENT_INTERNAL_TOKEN` 只作为 HMAC key，不出现在请求里。

**理由**：内网不等于可信；时间戳 + nonce 让 Python 可以校验时间窗并防重放。M4-02 必须实现同一算法，文档已写死在设计文档 4.2。

**代价**：Python 侧需要缓存 nonce（建议 TTL 5 分钟），并允许 ±300 秒时钟偏差。

## D-M3-10 profile 在 M3 只做最小读取

**决策**：M3 建 `tb_user_preference` 并实现 `GET /internal/agent/profile`（Top N，默认 8，最多 20，权重保留 3 位小数）；行为消费、归一化、衰减与 `PUT /profile` 留给 M6-02/M6-04。

**理由**：G3 需要读接口结构稳定，Agent 才能接入；但画像写入依赖行为事件与权重模型，属于 M6。先建表避免 M6 再改接口契约。

## D-M3-11 BFF 客户端：连接 300ms、首包 1s、整条流 5 分钟

**决策**：Reactor Netty 连接超时 300ms、响应头超时 1s；SSE 流整体 5 分钟硬超时；下游断开即取消上游；错误映射 `AGENT_UNAVAILABLE`（503）或 `RATE_LIMITED`（429）。SSE 处理用独立有界线程池（core 16 / max 64 / queue 200）。

**理由**：Python 挂掉时 BFF 必须快速失败，不能占满 Tomcat 线程；聊天是长连接，不能用 1.5 秒读超时误杀。

## D-M3-12 已知边界

1. `PUT /internal/agent/profile` 未实现，设计文档已标注属于 M6。
2. 普通券领取不扣库存（数据模型无库存列），M6 做券工具时再补。
3. 内部接口只靠委托令牌保护，没有做 IP 白名单；Nginx 只反代 `/api`，内部路径不对外。
4. 审计事件暂无消费者；G1-B 的 Agent 审计闭环随 M6 验收。
5. 真实 G3 证据需在 Windows 真机执行 `scripts/verify-m3.ps1`（沙箱无法访问本机 MySQL/Redis/Java）。
