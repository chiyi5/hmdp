# G2 证据索引（2026-11-23）

| G2 指标 | 证据文件 | 关键结果 |
| --- | --- | --- |
| 2,000 并发不超卖、订单与库存一致 | `m2-load-20261123-141306.log` | 202=100、200=1900、无 401/429/5xx；订单 100、MySQL 库存 0、Redis 0、去重集合 100。P99 由压测脚本如实记录，**不作为 G2 门禁**（留给 M7-07） |
| 同一用户重复点击只产生一个请求/订单 | `m2-repeat-20261123-135444.log` | 10 次点击同一 requestId；订单 1；Redis 库存 9 |
| 重复消息/消费者暂停不丢不重 | `m2-fault-20261123-141427.log` | 暂停 25s 期间 0 单；恢复后 CREATED；重投后订单仍 1、消费日志 1 |
| Broker 短时不可用 | `m2-fault-20261123-141427.log` | 暂停时接单 202；恢复后 CREATED；订单 1、库存 4、Redis 4 |
| 延迟消息取消 + 已支付不误取消 | `m2-timeout-20261123-135454.log` | 10 秒后订单 status=4、库存只回补一次；status=2 的订单保持 2 |
| 对账只做安全修复 | `m2-reconcile-20261123-141517.log` | REDIS_LOW→AUTO_INCR；REDIS_HIGH→ALERT 不扣减；MISSING→REBUILT |
| Redis 丢失时结果接口正确 | `m2-reconcile-20261123-141517.log` | 删除 request/reqmap 后仍返回 CREATED 且 orderId 一致 |
| 前端 202 轮询 | 浏览器实测 2026-11-23（用户确认“成功”）；截图建议存 `m2-frontend-polling.png` | 点击 → 排队 → 抢购成功，轮询正常 |

## 复现命令

```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\verify-m2-g2.ps1 -Group repeat
powershell -ExecutionPolicy Bypass -File .\scripts\verify-m2-g2.ps1 -Group timeout
powershell -ExecutionPolicy Bypass -File .\scripts\verify-m2-g2.ps1 -Group fault
powershell -ExecutionPolicy Bypass -File .\scripts\verify-m2-g2.ps1 -Group reconcile
powershell -ExecutionPolicy Bypass -File .\scripts\load-m2-seckill.ps1 -Total 2000 -Concurrency 200

# M2 自身 DoD 证据
powershell -ExecutionPolicy Bypass -File .\scripts\run-m2-mvn-test.ps1
powershell -ExecutionPolicy Bypass -File .\scripts\check-m2-frontend.ps1
```

前端截图：按 `check-m2-frontend.ps1` 输出的人工步骤，把“已进入排队/抢购成功”截图保存为 `docs\evidence\m2-frontend-polling.png`。

## 说明

- 超时验证使用 `SECKILL_TIMEOUT_DELAY_LEVEL=3`、`SECKILL_PAY_TIMEOUT_MINUTES=1`；
- 压测使用 2,000 个独立用户 token，限流临时调到 100,000/s；
- 取证配置由 `scripts/set-m2-evidence-env.ps1` 写入本地 env，验完应恢复默认值；
- M1 IT 证据：`m1-it-20261123-115424.log`（消费者重启后消息重投）。
