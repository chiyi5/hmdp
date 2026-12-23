# M3 证据索引

> 生成时间：2026-11-23
> 目标：G3 信任边界与内部工具 API。**已通过：真机 PASS=31 / FAIL=0 / SKIP=0。**

## 1. 沙箱单测

| 证据 | 说明 |
| --- | --- |
| `m3-mvn-test-20261123-154957.log` | `mvn test`：100 run / 0 fail / 2 skip，BUILD SUCCESS |
| M3 新增 43 项 | 令牌、鉴权、契约、领券、幂等、审计脱敏、BFF mock |

复现：

```bash
mvn test
```

## 2. 真机 G3（已通过）

| 证据 | 说明 |
| --- | --- |
| `m3-verify-20261123-161343.log` | **PASS=31 / FAIL=0 / SKIP=0**（PowerShell 5.1 默认 UTF-16，用 `Get-Content` 查看） |
| 鉴权矩阵 | 无令牌/伪造/过期/错误受众 401；只读令牌写接口 403 `TOOL_UNAUTHORIZED` |
| 读接口 | `shops/search` 5 条裁剪 + total=9、`shops/1`、`vouchers`、`profile`、`orders/result` 全部 200 |
| 幂等 | 领券同 key 重放同一结果、换 key `VOUCHER_ALREADY_CLAIMED`；秒杀同 key 同一 requestId |
| 越权 | 用户 B 查用户 A 的 requestId → 403 `FORBIDDEN` |
| 审计 | `tool=get_shop_detail user=3014`，按 traceId 可串联 |

复现：

```powershell
cd "D:\BaiduNetdiskDownload\资料\hm-dianping"
powershell -ExecutionPolicy Bypass -File .\scripts\verify-m3.ps1 `
  2>&1 | Tee-Object -FilePath docs\evidence\m3-verify-$(Get-Date -Format yyyyMMdd-HHmmss).log
```

前置：`start-hmdp.ps1 -Rebuild` 已启动、本机 `redis-cli` 可用、`%USERPROFILE%\.hmdp\hmdp.env` 配了 `ADMIN_TOKEN`。

## 3. 结论

G3 六条门禁均有真机证据，M3 关闭，进入 M4 Agent 基础服务。
