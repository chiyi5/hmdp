# M3 执行报告：信任边界与内部工具 API

> 计划：`docs/project-plan.md` 第 5 节；决策：`docs/decisions/M3-decisions.md`
> 日期：2026-11-23
> 状态：**G3 通过**。真机验证 PASS=31 / FAIL=0 / SKIP=0（见第 6 节）

## 1. 完成概览

| 任务 | 状态 | 产出 |
| --- | --- | --- |
| M3-01 委托令牌 | ☑ 真机通过 | 独立 RSA 密钥、`DelegationTokenService`、`DelegationTokenCodec`、离线签发工具 |
| M3-02 内部鉴权 | ☑ 真机通过 | `InternalAuthFilter`、`ScopeAuthInterceptor`、`@RequireScope`、jti 黑名单 |
| M3-03 API 骨架 | ☑ 真机通过 | `InternalAgentController`、统一响应、错误码、`Idempotency-Key` 校验 |
| M3-04 读接口 | ☑ 真机通过 | 五个只读接口 + `tb_user_preference` 最小读取 |
| M3-05 领券表 | ☑ 真机通过 | `tb_user_voucher`、Entity/Mapper/Service、重复领取业务码 |
| M3-06 写接口 | ☑ 真机通过 | claim / seckill + Redis 幂等映射 |
| M3-07 工具审计 | ☑ 真机通过 | `tb_agent_tool_audit`、`AGENT_AUDIT` 事件、按 traceId 查询 |
| M3-08 BFF 客户端 | ☑ mock 服务通过 | `AgentBffService`、HMAC 签名、超时/取消/503 映射、SSE 线程池 |

沙箱 `mvn test`：**100 项通过，0 失败，2 跳过**（跳过的是需要 Docker 的 IT 与默认关闭的 Spring 上下文冒烟）。其中 M3 新增 43 项。

## 2. 代码落点

**鉴权与令牌**

- `src/main/java/com/hmdp/config/AgentDelegationConfig.java`：委托令牌专用密钥 Bean。
- `src/main/java/com/hmdp/internal/auth/DelegationTokenCodec.java`：纯签发逻辑（服务端与离线工具共用）。
- `src/main/java/com/hmdp/internal/auth/DelegationTokenService.java`：签发、验签、aud/iss/exp、jti 黑名单、撤销。
- `src/main/java/com/hmdp/internal/auth/InternalAuthFilter.java`：`/internal/agent/*` 的身份过滤器。
- `src/main/java/com/hmdp/internal/auth/ScopeAuthInterceptor.java`：按注解校验 scope，fail-closed。
- `src/main/java/com/hmdp/config/InternalAgentConfig.java`：filter/interceptor 装配与顺序。
- `src/main/java/com/hmdp/tools/DelegationTokenCli.java`：验证脚本用的离线签发工具。

**内部 API**

- `src/main/java/com/hmdp/internal/api/InternalAgentController.java`
- `src/main/java/com/hmdp/internal/api/InternalApiResponse.java`、`InternalErrorCode.java`
- `src/main/java/com/hmdp/internal/api/InternalApiExceptionAdvice.java`、`InternalCodeHeaderAdvice.java`
- `src/main/java/com/hmdp/internal/read/InternalAgentReadService.java`
- `src/main/java/com/hmdp/internal/write/VoucherClaimService.java`、`AgentIdempotencyService.java`
- `src/main/java/com/hmdp/internal/dto/*`：`ShopSummary`、`ShopDetail`、`VoucherSummary`、`ListResult`、`ProfileResponse`、`WriteResult`

**审计**

- `src/main/java/com/hmdp/internal/audit/AgentAuditInterceptor.java`、`AgentAuditService.java`
- `src/main/java/com/hmdp/internal/audit/AuditArgsSummarizer.java`、`ToolNameResolver.java`
- `src/main/java/com/hmdp/internal/audit/AdminAgentAuditController.java`（`GET /admin/agent-audit?traceId=`）
- `src/main/java/com/hmdp/mq/event/payload/AgentAuditEvent.java`

**BFF**

- `src/main/java/com/hmdp/agent/bff/AgentBffService.java`
- `src/main/java/com/hmdp/agent/bff/InternalHmacSigner.java`
- `src/main/java/com/hmdp/agent/bff/AgentStreamEvent.java`、`AgentCallException.java`
- `src/main/java/com/hmdp/config/AgentSseExecutorConfig.java`

**数据库**

- `src/main/resources/db/migration/V6__m3_agent_trust.sql`
- 新增 `tb_user_voucher`、`tb_user_preference`、`tb_agent_tool_audit`，均为独立新表，不改动 M2 订单/请求表。

## 3. 接口契约

所有内部接口前缀 `/internal/agent`，鉴权头 `Authorization: Bearer <delegation>`，响应统一：

```json
{ "code": "OK", "message": "success", "data": {}, "traceId": "..." }
```

| 方法 | 路径 | scope | 说明 |
| --- | --- | --- | --- |
| GET | `/shops/search` | `tools:read` | `keyword/typeId/x/y/maxAvgPrice/sortBy/page`；最多 5 条 + `total` |
| GET | `/shops/{id}` | `tools:read` | 店铺详情 + 最多 5 张券 |
| GET | `/vouchers` | `tools:read` | `shopId` 或 `voucherId`，`limit` 1-20 |
| GET | `/orders/result/{requestId}` | `tools:read` | 只允许 sub 本人；越权 403 |
| GET | `/profile` | `tools:read` | Top N 标签（默认 8，最多 20） |
| POST | `/vouchers/{id}/claim` | `tools:write` | 必须 `Idempotency-Key`；普通券领取 |
| POST | `/seckill/{id}` | `tools:write` | 必须 `Idempotency-Key`；返回 202 + `requestId` |
| GET | `/admin/agent-audit?traceId=` | `X-Admin-Token` | 按 traceId 查审计 |

错误码见设计文档 5.4；M3 新增 `ORDER_NOT_FOUND`、`VOUCHER_NOT_FOUND`、`VOUCHER_NOT_CLAIMABLE`、`VOUCHER_ALREADY_CLAIMED`、`VOUCHER_IS_SECKILL`、`BUSINESS_REJECTED`、`INTERNAL_ERROR`。

## 4. 数据库变更

V6 迁移在启动时由 `DbMigrationRunner` 执行，全部 `CREATE TABLE IF NOT EXISTS`：

| 表 | 关键约束 | 用途 |
| --- | --- | --- |
| `tb_user_voucher` | `uk_user_voucher(user_id, voucher_id)` | 普通券领取，重复领取由唯一键兜底 |
| `tb_user_preference` | `uk_user_tag(user_id, tag)`、`idx_user_weight` | 画像读取；M6 写入 |
| `tb_agent_tool_audit` | `idx_trace`、`idx_user_created`、`idx_tool_created` | 工具调用审计 |

## 5. 配置与密钥

新增环境变量（模板已更新 `config/hmdp.env.example`）：

```text
AGENT_DELEGATION_PRIVATE_KEY_PATH=%USERPROFILE%\.hmdp\keys\agent_delegation_private.pem
AGENT_DELEGATION_PUBLIC_KEY_PATH=%USERPROFILE%\.hmdp\keys\agent_delegation_public.pem
AGENT_DELEGATION_ISSUER=hmdp-java
AGENT_DELEGATION_AUDIENCE=hmdp-agent-tools
AGENT_DELEGATION_TTL=300
AGENT_INTERNAL_TOKEN=<BFF 与 Python 共享的 HMAC 密钥>
```

`start-hmdp.ps1` 首次启动会调用 `KeyGen` 同时生成用户 JWT 与委托令牌两套密钥；已存在的会自动跳过。`AGENT_INTERNAL_TOKEN` 为空时服务可以启动，但 `AgentBffService` 调 Python 会立刻返回 `AGENT_UNAVAILABLE`（fail-fast），不会发出无签名请求。

## 6. 验证

### 6.1 沙箱已执行

```bash
mvn test
# Tests run: 100, Failures: 0, Errors: 0, Skipped: 2 — BUILD SUCCESS
# 日志：docs/evidence/m3-mvn-test-20261123-154957.log
```

M3 新增单测覆盖：

- 委托令牌：正常签发、过期、错误 aud、错误 iss、篡改签名、jti 撤销、不能当用户 access token。
- 鉴权：无令牌 401、伪造 401、过期 401、只读令牌写接口 403、userId 不一致 403、未标注 scope 403。
- 契约：错误码映射、缺参数 400、订单不存在 404、幂等重放同一响应。
- 领券：成功、重复领取、秒杀券拒绝、券不存在/失效。
- 幂等：PROCESSING 冲突、完成回放、Redis 故障 fail-closed、释放锁。
- 审计：查询参数与 JSON body 脱敏、长度截断、路径→工具名映射。
- BFF：真实本地 HTTP mock 校验 Authorization/委托令牌/签名/trace 头、SSE 两事件、503、连接失败、取消、缺内部 token 快速失败。

### 6.2 真机 G3 证据

前置：服务已启动（`start-hmdp.ps1 -Rebuild`，让新类生效）、本机 `redis-cli` 可用、已执行过编译。

```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\verify-m3.ps1 `
  2>&1 | Tee-Object -FilePath docs\evidence\m3-verify-$(Get-Date -Format yyyyMMdd-HHmmss).log
```

2026-11-23 16:13 真机最终结果：**PASS=31 / FAIL=0 / SKIP=0**，日志 `docs/evidence/m3-verify-20261123-161343.log`（PowerShell 5.1 默认 UTF-16；可用 `Get-Content` 查看）。

覆盖并通过：

1. 无令牌/伪造/过期/错误受众 → 401，`X-Internal-Deny=EXPIRED`；
2. 只读令牌调用写接口 → 403 `TOOL_UNAUTHORIZED`；
3. 五个读接口 200；`shops/search` 裁剪 5 条并带 `total=9`；`profile.userId` 等于令牌 sub；
4. 领券同一幂等键重放返回同一结果，换 key 重复领取返回 `VOUCHER_ALREADY_CLAIMED`；
5. 秒杀同一幂等键返回同一 `requestId`，结果接口最终状态 `CREATED`；
6. 用户 B 查询用户 A 的 requestId → 403 `FORBIDDEN`；
7. 按 traceId 查到审计：`tool=get_shop_detail user=3014`。

### 6.3 G3 对照（当前）

| G3 要求 | 状态 |
| --- | --- |
| 未携带/错误委托令牌全部拒绝 | ✅ 真机 401 矩阵通过 |
| 越权全部 403 | ✅ 真机跨用户 403 + 只读越权 403 |
| 读接口结构与 5.2 一致、结果可控 | ✅ 真机五个接口通过，裁剪 5 条 |
| 领券/秒杀幂等不产生第二次副作用 | ✅ 真机同 key 重放、换 key 业务拒绝 |
| 每次调用有审计、可按 traceId 还原 | ✅ 真机按 traceId 查到 `get_shop_detail` |
| BFF 在 Python 不可用时快速失败 | ✅ mock 服务测试（503/连接失败/取消） |

**结论：G3 通过，M3 关闭，允许进入 M4。**

## 7. 已知边界与风险

1. **ADMIN_TOKEN 已启用**：本机 `hmdp.env` 现配置了管理令牌；交付/换机时若留空，`/admin/**` 会按 fail-closed 关闭，审计查询脚本会 SKIP。
2. **普通券无库存**：`tb_voucher` 没有库存列，M3 领取只记录有效领取，不扣库存；M6-05 再补库存与核销。
3. **`PUT /profile` 未实现**：设计文档已标注属于 M6。
4. **审计同步写库**：DB 故障时审计会丢，只留错误日志；不影响业务。事件消费者留到 M6。
5. **内部秒杀按用户限流**：绕过 IP 桶，需要 M6-08 用户级配额补齐防刷。
6. **HMAC 依赖 Python 实现一致**：M4-02 必须按设计文档 4.2 的算法校验时间窗与 nonce；联调时先跑一次签名互通测试。
7. **委托令牌撤销依赖 Redis**：Redis 不可用时内部鉴权 fail-closed（503），不会放行。

## 8. 与 M4 的衔接

- M4-02 按设计文档 4.2 实现 HMAC 校验；共享密钥用 `AGENT_INTERNAL_TOKEN`。
- M4-04 的 Java 客户端直接调用本文第 3 节接口；userId 永远不在参数里传，只从委托令牌取。
- M4-13 的 BFF 对话接口在请求开始时签发委托令牌（`DelegationTokenService.issue`，scope 按模式裁剪），把 `IssuedToken` 交给 `AgentBffService.streamChat`，流结束自动撤销。
- M4-12 的三个只读工具对应 `shops/search`、`shops/{id}`、`vouchers`；`profile` 在 M4 可先不接。
