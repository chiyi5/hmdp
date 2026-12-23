# M4 证据索引

> 生成时间：2026-11-24
> 目标：G4 Agent 基础服务。**已通过：Mock/真实 DeepSeek 各 17/17，20 条回归 20/20。**

## 1. 沙箱单测

| 证据 | 说明 |
| --- | --- |
| `m4-pytest-20261124-164838.log` | Python：42 passed |
| `m4-mvn-test-20261123-165034.log` | Java：108 run / 0 fail / 2 skip |

```bash
cd agent && pytest -q
mvn test
```

## 2. 真机 G4

| 证据 | 说明 |
| --- | --- |
| `m4-verify-mock-20261123-171950.log` | Mock 模式：**PASS=17 / FAIL=0** |
| `m4-verify-real-20261124-160515.log` | 真实 DeepSeek 模式：**PASS=17 / FAIL=0** |
| `m4-regression-20261124-164721.json` | 20 条回归：**20/20，工具成功率 1.0，首字 P95=492ms** |

两种模式均覆盖：未登录 401、SSE `meta/tool_start/tool_end/delta/done`、会话创建与历史（user+assistant 落库）、跨用户 403、越界问题不调用工具、聊天页 200。

回归覆盖：推荐 4、详情 4、券 4、越界 4、模糊 4；工具调用 25/25 成功；无工具幻觉。

**首字口径**：492ms 是首个 `delta` 内容片段（含由工具结果生成的确定性 grounding 开场），不是模型首 token；纯模型首 token 约 1–3.8s。面试讲解时要说明这个定义。

复现：

```powershell
cd "D:\BaiduNetdiskDownload\资料\hm-dianping"
powershell -ExecutionPolicy Bypass -File .\scripts\apply-m4-nginx.ps1
powershell -ExecutionPolicy Bypass -File .\start-hmdp.ps1 -Rebuild
powershell -ExecutionPolicy Bypass -File .\scripts\verify-m4.ps1 -ExpectLlmMode real
powershell -ExecutionPolicy Bypass -File .\scripts\run-m4-regression.ps1
```

## 3. 结论

G4 五条门禁均有真机证据，M4 关闭，进入 M5 RAG。
