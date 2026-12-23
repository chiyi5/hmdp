# M2 执行报告

> 计划：`docs/project-plan.md` 第 4 节
> 决策：`docs/decisions/M2-decisions.md`
> 设计：`docs/backend-agent-design.md` 3.3 / 3.7 / 附录 G
> 执行日期：2026-11-23

## 1. 结论

M2 的 13 项代码与脚本已落地，沙箱内 `mvn test` 57 项通过。**G2 的六条指标均已有真机证据**（见 `docs/evidence/m2-summary.md`），当前等待审批签字。

## 2. 任务状态

| 编号 | 状态 | 说明 |
| --- | --- | --- |
| M2-01 | ☑ | 版本化迁移 V1–V5 已在真机执行；`tb_seckill_request` / `tb_reconcile_log` / `initial_stock` / 订单唯一约束全部生效，V5 逐条修复幂等。 |
| M2-02 | ☑ | `SeckillRequest` 领域模型、六状态映射、CAS 更新；状态机单测。 |
| M2-03 | ☑ | 预扣改造：reqmap 复用、DB 活跃请求兜底、Lua 预扣、请求记录、500ms 发送；单测 + 真机重复点击。 |
| M2-04 | ☑ | 三态发送：202 / 503 / UNKNOWN 分支与补偿；单测 + Broker 暂停真机验证。 |
| M2-05 | ☑ | 订单消费者：幂等、活跃订单检查、扣库存+落单同事务、afterCommit 回写与延迟消息、耗尽置失败补偿；2000 并发落单 100/100。 |
| M2-06 | ☑ | 5 分钟延迟消息；测试环境 level 3 实测 10 秒触发。 |
| M2-07 | ☑ | 超时消费者 CAS 取消；真机验证 status=4、库存只回补一次、已支付不误取消。 |
| M2-08 | ☑ | SENDING_UNKNOWN 10 秒核查 + QUEUED 2 分钟兜底；Broker 暂停后请求收敛。 |
| M2-09 | ☑ | 旧超时任务降级为兜底扫描，Redis 锁 + 复用 cancelOrder；与延迟消息并发不重复补偿。 |
| M2-10 | ☑ | 对账分类与安全修复；真机注入 REDIS_LOW/HIGH/MISSING，`tb_reconcile_log` 可查。 |
| M2-11 | ☑ | 结果接口 Redis→DB→订单 + 归属校验；真机验证 Redis 请求缓存丢失后回源；单测覆盖 PAID/越权/404。 |
| M2-12 | ☑ | 秒杀页 202 轮询已修复并在浏览器实测成功（2026-11-23）：排队 → 抢购成功；截图建议补存 `docs/evidence/m2-frontend-polling.png`。 |
| M2-13 | ☑ | 2,000 并发压测通过；重复点击脚本与 MySQL/Redis 一致性核对脚本均已执行。 |

## 3. 关键实现

**接单**：限流 → 时间窗 → reqmap/DB 活跃请求复用 → Lua 预扣 → 写 `tb_seckill_request` → Redis Hash/reqmap → 500ms 同步发送。发送失败走补偿 Lua；UNKNOWN 置状态 4，由核查任务收敛。

**落单**：`SeckillOrderConsumer` 在 M1 消费基座内执行：消费日志幂等 → 活跃订单检查 → `UPDATE stock-1 WHERE stock>0` → 插订单（request_id/活跃唯一键兜底）→ 回写请求 → 提交后写 Redis 并发送 5 分钟延迟消息。重试耗尽时 `onExhausted` 置 FAILED 并回补。

**超时**：延迟消息与兜底扫描共用 `cancelOrder`，CAS 只有一次能成功；Redis 回补在事务提交后执行，并用 `seckill:compensated:order:{id}` 去重。

**核查**：SENDING_UNKNOWN 超过 10 秒查订单，有则 CREATED，无则 FAILED + 回补；QUEUED 超过 2 分钟同样收尾，覆盖消费者进死信的情况。

**对账**：每 10 分钟抢锁核对 Redis/MySQL/有效订单/初始库存；`REDIS_LOW` 自动补到 MySQL，其余只告警，写 `tb_reconcile_log`。

**结果**：Redis → DB 请求 → 订单回填；归属校验失败 403；SSE 每 500ms 推送，Nginx 对 stream 关闭 buffering。

## 3.1 本轮修复（审批打回项）

1. **k6 路径**：两个脚本的请求改为 `${BASE}/api/voucher-order/...`，与 Nginx 的 `/api` 反代一致；之前会落到静态目录 404。
2. **Redis 库存自愈**：新增 `SeckillStockService`，接单前缺失时按 MySQL 懒加载重建，启动完成后预热未结束活动；对账新增 `MISSING` 分类，key 缺失会重建并写 `tb_reconcile_log`（`REBUILT`/`ALERT`），不再静默当成 OK。
3. **前端入库**：改过的 `shop-detail.html` 复制到 `frontend/hmdp/`，`frontend/README.md` 写明部署到 `nginx/html/hmdp`；仓库内可复核、M8 可重建。
4. **故障注入接口**：新增 `AdminSeckillOpsController`（ADMIN_TOKEN）：暂停/恢复消费组、按同一 requestId 重投事件、手动触发对账。事件 `eventId` 复用 `requestId`，重投可精确命中消费幂等键。
5. **证据脚本**：新增 `scripts/verify-m2-g2.ps1`，覆盖重复点击、延迟取消（含已支付不误取消）、消费者暂停/恢复 + 重复投递、对账差异注入；输出自动写入 `docs/evidence/`。
6. **压测发现的限流器 bug**：`rate_limit.lua` 每次请求都把 `ts` 覆盖为当前时间，连续流量下 `elapsed` 永远不足 1 秒，令牌不再补充。已改为只在真正补充令牌时推进 `ts`；同时启动日志打印实际 `limit/capacity`，压测脚本清理残留限流桶并自动刷新过期 token。
7. **前端响应解包 bug**：`common.js` 的 axios 拦截器返回的是整个 `Result`，页面最初按 `result.data` 再解构，导致 `success` 永远 undefined，POST 成功后直接提示“抢购失败”且不进入轮询。已改为 `res.data` 取 payload，并在浏览器实测通过。

**迁移健壮性**：迁移脚本按 UTF-8 读取（避免 Windows 默认 GBK 把中文注释读坏），逐条执行；对“表/列/索引已存在”（MySQL 1050/1060/1061）容忍并跳过。这样上次启动在部分 DDL 成功后中断时，直接续跑不会因为 `Duplicate column name` 卡死。V4 是多子句 ALTER，若其中一列已存在会整条被跳过，因此补 V5 把每个列/索引拆成独立语句，逐条补齐。

**注入命名**：`@Resource` 先按字段名匹配。`SeckillReconcileService` 的字段曾命名为 `voucherMapper`，与旧的 `VoucherMapper` Bean 同名导致类型不匹配；已统一改为 `seckillVoucherMapper` / `voucherOrderMapper`，避免与现有 Bean 名称碰撞。

## 4. 沙箱内验证

| 验证 | 结果 |
| --- | --- |
| `mvn -DskipTests compile` | BUILD SUCCESS |
| `mvn test` | 57 run / 0 fail / 2 skipped |
| 状态机 | 6 状态映射、合法/非法流转 |
| 预扣 | 限流 429、复用 requestId、库存不足、OK/FAILED/UNKNOWN 分支 |
| 取消 | CAS 成功回补、CAS 失败不回补、已支付跳过 |
| 对账 | OK / REDIS_LOW / REDIS_HIGH / OVER_SOLD / MYSQL_MISMATCH |
| 结果 | 缓存命中 PAID、DB 回填、越权 403、404 |
| 库存自愈 | key 命中不回源、缺失按 MySQL 重建、活动不存在返回 null |
| IT 基座 | `MqReliabilityIT` 现在会重建基础 schema 并重放 V1–V4，避免空 `hmdp_it` 库缺表 |

## 5. 真机执行（G2）

```powershell
cd "D:\BaiduNetdiskDownload\资料\hm-dianping"

# 1. 迁移 + 启动（首次会执行 V2–V4；有重复活跃订单会直接失败并提示去重脚本）
powershell -ExecutionPolicy Bypass -File ".\start-hmdp.ps1" -Rebuild

# 2. 快速验证超时链路：在 %USERPROFILE%\.hmdp\hmdp.env 增加
#    SECKILL_TIMEOUT_DELAY_LEVEL=3        # 10 秒
#    SECKILL_PAY_TIMEOUT_MINUTES=1        # 兜底扫描按 1 分钟
#    SECKILL_RATE_LIMIT=100000            # 压测时临时放宽
#    SECKILL_RATE_CAPACITY=100000
#    然后重启服务

# 3. 页面验证：登录 → 店铺详情 → 限时抢购 → 排队 → 成功/失败；重复点击只产生一个 requestId

# 3.5 一键端到端（自动建券、登录、下单、轮询、三方核对）
powershell -ExecutionPolicy Bypass -File ".\scripts\verify-m2-flow.ps1"

# 3.6 G2 证据（重复点击 / 延迟取消 / 故障注入 / 对账注入）
#     需要 ADMIN_TOKEN，超时验证需要 SECKILL_TIMEOUT_DELAY_LEVEL=3
powershell -ExecutionPolicy Bypass -File ".\scripts\verify-m2-g2.ps1" -Group all

# 4. 重复点击脚本
$env:TOKEN = "<浏览器 sessionStorage 里的 token>"
$env:VOUCHER_ID = "1"
k6 run loadtest/repeat-click.js

# 5. 接单压测（2,000 VU；只把“不超卖、订单与库存一致”当门禁，P99 只记录）
powershell -ExecutionPolicy Bypass -File ".\scripts\load-m2-seckill.ps1" -Total 2000 -Concurrency 200

# 可选 k6（P99 如实输出，不设通过线）
# $env:TOKENS_FILE = "target\m2-tokens.txt"; $env:VOUCHER_ID = "1"; k6 run loadtest/seckill.js

# 6. 三方一致性核对
powershell -ExecutionPolicy Bypass -File ".\scripts\verify-seckill.ps1" -VoucherId 1

# 7. 真机单测留证
powershell -ExecutionPolicy Bypass -File ".\scripts\run-m2-mvn-test.ps1"

# 8. 前端静态/HTTP 复核（截图另存 docs\evidence\m2-frontend-polling.png）
powershell -ExecutionPolicy Bypass -File ".\scripts\check-m2-frontend.ps1"
```

说明：`load-m2-seckill.ps1` 用 C# 压测器逐请求计时，输出 P50/P95/P99/Max；**P99 不作为 G2 门禁**，性能达标留给 M7-07。管理接口请求直连 `127.0.0.1:8081/admin/**`（Nginx 只反代 `/api`），`-AdminToken` 必须是真实值。

## 6. G2 对照

| G2 要求 | 结果 |
| --- | --- |
| 2000 并发不超卖、订单数与库存一致 | ✅ 202=100、200=1900、无 401/429/5xx；订单 100、库存 0、Redis 0、集合 100 |
| 同一用户重复点击只产生一个请求/订单 | ✅ 10 次点击同一 requestId，订单 1 |
| 重复消息、消费者宕机、Broker 短暂不可用不丢不重 | ✅ 暂停消费 25s 不落单、恢复后 CREATED；重投后订单仍 1；Broker 暂停 202→CREATED 一致 |
| 延迟消息按时触发，已支付订单不误取消 | ✅ 10 秒取消、库存只回补一次；status=2 订单保持 2 |
| 对账能发现人为差异且只安全修复 | ✅ REDIS_LOW 自动 INCR；REDIS_HIGH 只告警；MISSING 重建 |
| Redis 丢失时结果接口仍正确 | ✅ 删除 request/reqmap 后回源 DB 返回 CREATED + 原 orderId |

证据文件与复现命令见 `docs/evidence/m2-summary.md`。

## 7. 已知边界与风险

1. **支付未实现**：订单停留在未支付，5 分钟取消；不涉及真实支付、退款、核销。
2. **迁移一次性**：V4 依赖历史数据无重复活跃订单；有重复时启动失败，需先执行 `docs/sql/m2-dedup-voucher-order.sql`。部分 DDL 失败后重试需要人工检查列状态。
3. **UNKNOWN 与 QUEUED 兜底的时间窗**：核查 10 秒、QUEUED 2 分钟；若消费者长时间阻塞，可能出现“核查判失败但随后消费者又落单”的窗口。当前用 `seckill:compensated` 守卫与订单唯一键兜底，M7 会做故障注入验证。
4. **SSE 依赖 Nginx 配置**：已给 `/api/voucher-order/stream/` 单独关闭 buffering，换机器要重新合并。
5. **压测 token**：没有自动化登录脚本，需要从浏览器或登录接口取 token；这是演示项目的取舍。
6. **故障注入接口**：`/admin/seckill/**` 只应在本地/测试环境开启，生产要禁用或加 IP 白名单。
