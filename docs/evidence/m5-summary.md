# M5 证据索引

日期：2026-11-24（2026-12-09 真机通过）

| 证据 | 文件 | 结论 |
| --- | --- | --- |
| **真机验收（G5 签字）** | `m5-verify-20261209-164647.log` | **PASS=28 / FAIL=0 / SKIP=0**：四类取数、401/403/400、重建与别名、30 秒同步、删除/恢复、评测、单测全过 |
| 真机评测（真实 Qdrant，mock embedding） | `m5-eval-20261209-164647.json` | Recall@5 0.9792、MRR 0.8085、nDCG@10 0.8573、引用准确率 0.9792、P95 15.28ms、越界拒答率 0.9167 |
| 历史真机轮次 | 12/8 → 22/6 → 25/1（`m5-verify-20261209-154011/161432/164003.log`） | 根因与修复见 `M5-execution-report.md` 2.4–2.6 |
| Python 单测（2026-12-09 复核） | `m5-pytest-20261209-164519.log` | 88 passed（M4 42 → +46） |
| Java 单测（最终代码） | `m5-mvn-test-20261209-164225.log` | 126 run / 0 fail / 0 error / 2 skip（M4 108 → +18） |
| 沙箱离线评测（2026-12-09 复核） | `m5-eval-mock-20261209-164524.json` | Recall@5 0.9792、MRR 0.8085、nDCG@10 0.8573、引用准确率 0.9792、P95 8.72ms、越界拒答率 0.9167 |
| 真机重建 | 由 `verify-m5.ps1` 覆盖（含重建/别名/旧集合检查） | 单独运维可跑 `scripts/rebuild-rag.ps1` |
| **真实 embedding + rerank 评测（2026-12-22 补齐）** | `my-eval-real-v3.json` | 真实 `text-embedding-v3`（1024 维）+ `qwen3-rerank`（标定阈值 `0.5`），72 题：**Recall@5 = 1.0、Coverage@5 = 1.0、MRR = 0.9444、nDCG@10 = 0.9567、引用准确率 = 1.0、越界拒答率 = 1.0**，检索 P50 = 249.17ms / P95 = 450.87ms |
| **真实 DeepSeek 路由与回答评测（2026-12-22 补齐）** | `routing-holdout-v2.json` · `my-eval-answers-v2.json` | `deepseek-flash` 留出集路由 **28/28**、追问改写 **10/10**；回答评测未提及细节诚实拒答 **17/17**、冲突陷阱 **7/7** |

## 口径提醒

- `m5-eval-mock-*` 使用确定性哈希向量与词面重排，验证的是链路与指标脚本可复现，**不是语义效果**。
- 面试引用指标时必须区分 `embedding=mock` 离线管道基线（Recall@5=0.9792 / P95=15.28ms）与 `embedding=real` 真实语义基线（`my-eval-real-v3.json`，Recall@5=1.0 / MRR=0.9444 / P95=450.87ms）。
- 越界拒答率依赖重排模型各自标定的 `min_relevance`（离线 mock=0.05，真实 `qwen3-rerank`=0.5）；店内未提及细节题在检索层仅拦 2/12，由生成层 Prompt 二道拒答兜底。
