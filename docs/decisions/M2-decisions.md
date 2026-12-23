# M2 实施决策记录

> 对应计划：`docs/project-plan.md` 第 4 节；执行记录：`docs/M2-execution-report.md`。
> 记录日期：2026-11-23。

## D-M2-01 接单与落单分离，202 只代表“已受理”

**背景**：原链路 Redis Lua → `save(order)` → MySQL 扣减同步执行，三步之间没有事务边界。

**决策**：接口只做限流、时间窗、预扣、落请求记录、发消息；订单落库由消费者完成。202 表示 QUEUED 或 SENDING_UNKNOWN，真正成功以 `GET /voucher-order/result/{requestId}` 返回 CREATED 为准。

**代价**：前端必须轮询/SSE，不能立即拿到 orderId；用户看到“排队中”到“成功”有几百毫秒到几秒延迟。

**理由**：接单线程不再等待 MySQL 事务与唯一索引，P99 可以压到 100ms 以内；失败可以补偿，而不是“Redis 扣了但订单没落”。

## D-M2-02 SENDING_UNKNOWN 单独占 DB 状态 4

**决策**：`tb_seckill_request.status` 增加 4 = 发送未知；QUEUED=0、CREATED=1、FAILED=2、CANCELLED=3 保持不变。Redis Hash 使用枚举名，结果接口对外映射。

**理由**：发送超时后消息可能已入队，不能立即回补；需要 10 秒后按 requestId 查订单。如果与 QUEUED 共用状态，核查任务无法只扫“未知”这一类。

**代价**：状态从 5 个变成 6 个（含 PAID 仅由订单状态推导），需要维护映射表。

## D-M2-03 500ms 同步发送 + 三态处理

**决策**：接单使用 `syncSend`，超时 500ms。SEND_OK → 202 QUEUED；SEND_FAILED → 原子补偿 + 503；SEND_UNKNOWN → 置 4 + 202。

**理由**：异步发送后完全不知道结果，无法区分“明确失败”与“可能成功”。500ms 换来的是可补偿与不可补偿的边界。

**代价**：Broker 抖动时接单 RT 会接近 500ms；UNKNOWN 状态需要核查任务收尾。

## D-M2-04 幂等三层，消费日志与业务同事务

**决策**：请求层 `requestId + reqmap`；消费层 `tb_message_consume_log(event_id, consumer_group)`；数据层 `uk_request_id`、`uk_active_user_voucher`、`UPDATE stock-1 WHERE stock>0`。消费日志插入与业务写在同一个 `TransactionTemplate` 中。

**理由**：任意一层单独都不够：重复点击、MQ 重投、并发穿透分别需要不同保护。

## D-M2-05 秒杀不经过 outbox

**决策**：outbox 只用于内容变更、画像、审计等允许延迟的事件；秒杀订单直发 MQ + 请求状态机。

**理由**：outbox 默认 5 秒轮询，无法满足“接单 100ms”的承诺；秒杀需要明确的三态发送结果，而 outbox 只关心最终发出。

## D-M2-06 取消用 CAS，Redis 回补用补偿标记

**决策**：取消统一走 `SeckillCancelService.cancelOrder`，以 `UPDATE tb_voucher_order SET status=4 WHERE id=? AND status=1` 为唯一闸门；Redis 回补前抢占 `seckill:compensated:{scope}`（TTL 1 小时），保证多路径只回补一次。

**理由**：延迟消息与兜底扫描可能同时触发；发送失败、消费失败、核查失败也可能同时想回补。

## D-M2-07 对账只做安全方向自动修复

**决策**：`REDIS_LOW`（Redis < MySQL）自动 INCR 到 MySQL；`REDIS_HIGH`、`OVER_SOLD`、`MYSQL_MISMATCH` 只告警写日志，不自动扣减。

**理由**：Redis 低于 MySQL 只会让活动更保守，不会超卖；Redis 高于 MySQL 自动扣减可能掩盖真实超卖。对账结果写 `tb_reconcile_log`。

## D-M2-08 迁移版本化，V3/V4 拆分

**决策**：`DbMigrationRunner` 使用 `tb_schema_version` 记录执行进度；脚本按 UTF-8 读取并逐条执行，对“表/列/索引已存在”（MySQL 1050/1060/1061）容忍跳过，使部分执行后中断的库可以续跑；V3 只加 `initial_stock`，V4 只加订单约束，V5 把订单约束拆成单列/单索引语句做修复（V4 整条 ALTER 遇到已存在列会被跳过）。V4/V5 前预检重复活跃订单。

**理由**：MySQL 的 ALTER 是原子的，重复数据会让整条失败；拆分后 V3 的成果不会因为 V4 失败而重放。存在重复时启动直接失败并给出修复脚本，避免“自动改历史订单”。

## D-M2-09 限流参数可配置

**决策**：每 IP 每秒令牌数与桶容量由 `hmdp.seckill.rate-limit-per-second` / `rate-capacity` 配置，默认 2/2；超限返回 429。

**理由**：压测时 2000 VU 同出口 IP 会被 2/s 挡住，需要显式调高；默认值保持防刷能力。

## D-M2-10 结果查询与 SSE

**决策**：轮询为主、SSE 为辅。`GET /voucher-order/result/{requestId}` 读取顺序 Redis → `tb_seckill_request` → `tb_voucher_order`，缺失回填；SSE 每 500ms 推一次，终态关闭。Nginx 对 `/api/voucher-order/stream/` 单独关闭 buffering。

**理由**：轮询兼容性最好；SSE 体验更好但依赖代理配置，单独开 location 避免影响普通 API。

## D-M2-11 支付不在本期范围

**决策**：订单停留在未支付（status=1），5 分钟后由延迟消息取消；不实现真实支付、退款与核销。

**理由**：演示重点是“异步接单 + 一致性 + 补偿”，支付接入会引入第三方与对账范围，和 Agent 改造无关。

## D-M2-12 Redis 库存缺失必须自愈

**背景**：`seckill.lua` 在库存 key 不存在时返回 -1，原对账又把 `redisStock == null` 当成 OK 静默跳过。Redis 重启/flush/淘汰后活动会永久不可用。

**决策**：新增 `SeckillStockService`：接单前 `ensureStock` 按 MySQL 当前库存懒加载重建（`setIfAbsent`，TTL 2 天）；应用启动完成时预热所有未结束活动；对账新增 `MISSING` 分类，key 缺失时重建并写日志，重建失败才 `ALERT`。

**代价**：Redis 刚丢失时可能短暂按 MySQL 库存放行，正在排队但未落单的请求可能造成 Redis 比真实可售略高；由订单唯一键与 MySQL `stock>0` 兜底，对账会在下一轮发现 `REDIS_HIGH` 并告警。

## D-M2-13 故障注入走管理接口，不做测试代码开关

**决策**：`/admin/seckill/consumers/{suspend|resume}` 通过 `DefaultMQPushConsumer.suspend/resume` 暂停拉取；`/admin/seckill/redeliver` 用同一 requestId 重投；`/admin/seckill/reconcile/run` 手动触发对账。全部走 `ADMIN_TOKEN`。

**理由**：G2/M7 需要在不重启服务的前提下制造“消费者不拉取、重复消息、库存差异”；把开关放进业务代码会污染主链路。

**代价**：管理接口必须只在本地/测试环境开启。注意管理接口不在 Nginx 的 `/api` 反代内，取证脚本直连 `127.0.0.1:8081/admin/**`。

## D-M2-14 前端源码副本入库

**决策**：改过的 `shop-detail.html` 复制到 `frontend/hmdp/`，`frontend/README.md` 记录部署路径（`nginx/html/hmdp`）与依赖的 Nginx 配置。

**理由**：真实运行目录在仓库外，Git 不可见；不入库就无法复核 202 轮询改动，也无法在 M8 干净环境重建。

## D-M2-15 压测不依赖 k6

**决策**：新增 `scripts/load-m2-seckill.ps1`，用 .NET HttpClient 并发打接单接口并统计状态码/吞吐，结束后自动跑一致性核对；k6 作为可选方案保留，token 通过 `TOKENS_FILE` 读取，避免 Windows 环境变量长度限制。

**理由**：演示机器不一定安装 k6；Windows 单环境变量上限 32KB，2000 个 token 无法通过 `$env:TOKENS` 传递。

## D-M2-16 限流器按“补充令牌时推进 ts”

**背景**：压测发现 2000 并发下大量 429，即使 `capacity=100000`。原 Lua 每次请求都把 `ts` 写成 `now`，连续流量下 `elapsed` 永远不足 1 秒，`refill` 恒为 0，令牌耗尽后不再恢复。

**决策**：只在 `elapsed >= 1000` 真正补充令牌时把 `ts` 推进 `units * 1000`，未补充时保持原值。启动日志打印实际 `limit/capacity`；压测脚本先清 `seckill:rate:*` 并自动刷新过期 token。

**代价**：桶的补充精度为整秒，与之前一致；高并发下允许瞬时用满 capacity，这是压测配置的预期行为。

## D-M2-17 2,000 并发的门禁口径：只卡正确性，P99 只记录

**决策**：G2 的 2,000 并发只把“不超卖、订单与库存一致”作为通过条件；P50/P95/P99/Max 由压测脚本如实输出，不设通过线。k6 脚本移除了 `p(99)<100` 阈值。性能目标（P99 < 100ms）放在 M7-07 性能调优验收。

**理由**：G2 要证明的是并发正确性；性能数字受本机 CPU、Hikari 20 连接、每请求一次 MySQL 查询影响，把它当门禁会让 M2 卡在与本阶段无关的机器差异上。如实记录延迟分布反而能形成“瓶颈在 MySQL 查询与连接池”的可讲素材。

**代价**：M7-07 必须补性能达标证据，否则等于把指标悄悄丢掉。
