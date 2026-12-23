# M5 执行报告：RAG 检索与引用

> 计划：`docs/project-plan.md` 第 7 节；决策：`docs/decisions/M5-decisions.md`
> 日期：2026-11-24（2026-12-09 真机验收）
> 状态：**G5 通过（功能与链路），M5 关闭**。真机 `verify-m5.ps1` **PASS=28 / FAIL=0 / SKIP=0**；评测基线 `embedding=mock`，真实语义基线待补 DashScope Key 后复跑

## 1. 完成概览

| 任务 | 状态 | 产出 |
| --- | --- | --- |
| M5-01 文档模型 | ☑ 沙箱通过 | `V8__m5_rag.sql`（`tb_rag_document`、`tb_rag_faq` + 10 条 FAQ）、`RagDocument`/`RagFaq` 实体与 Mapper |
| M5-02 批量取数 | ☑ 沙箱通过 | `GET /internal/agent/rag/docs` 分页/增量；单文档 `GET /rag/docs/{docType}/{sourceId}`；四类规范化正文 |
| M5-03 切分器 | ☑ 单测通过 | `rag/chunker.py`：店铺 600 字、博客 450/60 重叠、评论 20 条聚合、FAQ 整篇 |
| M5-04 Embedding | ☑ 单测通过 | `clients/embedding.py`：通义 v3（批量 10/并发 4/429 退避）、SHA-256 缓存（文件/可选 Redis）、确定性 mock |
| M5-05 Qdrant 集合 | ☑ 单测通过 | `clients/qdrant.py`：dense 1024 + sparse、HNSW m16/ef100、7 个 payload 索引、别名原子切换 |
| M5-06 稀疏向量 | ☑ 单测通过 | `rag/sparse.py`：jieba + BM25，uint32 哈希，状态可持久化 |
| M5-07 索引幂等 | ☑ 单测通过 | `rag/ingest.py`：uuid5 点 ID、先删后写、hash 未变跳过 embedding、状态回写 |
| M5-08 混合检索 | ☑ 单测通过 | `rag/retriever.py`：dense/sparse 各 40 → RRF 20；过滤类型校验；Qdrant 故障回落关键词 |
| M5-09 重排 | ☑ 单测通过 | `rag/rerank.py`：gte-rerank 500ms 超时，失败保留 RRF 顺序；最低相关度阈值 |
| M5-10 上下文与引用 | ☑ 单测通过 | `rag/context.py`；KNOWLEDGE 图节点 `retrieve_knowledge`；`sources` 事件与 `[n]` 编号 |
| M5-11 内容变更同步 | ☑ 沙箱通过 | `CONTENT_CHANGED` 生产（店铺新增/修改、博客发布）、`ContentChangeConsumer`、Python `/internal/rag/sync` |
| M5-12 全量重建 | ☑ 沙箱通过 | `_next` 集合 → 校验 → 别名切换；`scripts/rebuild-rag.ps1`、`rollback-rag.ps1` |
| M5-13 评测 | ☑ 沙箱基线 | 48 篇合成语料 + 60 条黄金问题；`scripts/eval_rag.py`；报告 `evidence/m5-eval-mock-20261124-171559.json` |

## 2. 验证结果

### 2.1 单测与编译

| 套件 | 结果 | 证据 |
| --- | --- | --- |
| Python（pytest） | **88 passed**（M4 42 → +46） | `docs/evidence/m5-pytest-20261209-164519.log` |
| Java（mvn test） | **126 run / 0 fail / 0 error / 2 skip**（M4 108 → +18） | `docs/evidence/m5-mvn-test-20261209-164225.log` |
| Ruff | All checks passed | 本地命令（app/tests/scripts） |
| Java 编译 | `mvn -q -DskipTests compile` 通过 | 本地命令 |

2 个 skip 是 M1 遗留的环境依赖用例（Testcontainers / 真机 MQ），与 M5 无关。2026-12-09 首轮真机验证后的兼容性修复（见 2.4）已纳入，Java 126 项与 Python 88 项均在最终代码上通过。

### 2.2 离线评测（真实 Qdrant 引擎，mock embedding）

命令：`python scripts/eval_rag.py --output ../docs/evidence/m5-eval-mock-20261209-164524.json`
配置：`qdrant_mode=local`（qdrant-client 进程内，真实 HNSW/稀疏/RRF），`embedding=mock-hash-1024`，`rerank=mock-overlap`。

| 指标 | 目标 | 实测 |
| --- | --- | --- |
| Recall@5 | ≥ 0.80 | **0.9792** |
| MRR | ≥ 0.70 | **0.8085** |
| nDCG@10 | ≥ 0.75 | **0.8573** |
| 引用准确率 | ≥ 0.95 | **0.9792** |
| 检索 P95 | < 300ms | **8.72ms**（多次运行 8.7–18.2ms） |
| 越界拒答率 | 观测项 | **0.9167** |

分品类：`area_cuisine_budget` / `signature_dish` / `comparison` / `voucher_rules` 均 ≥ 0.91 Recall@5，详见报告 JSON。

**口径说明（面试必须主动说明）**：这组数字验证的是“切分 → 索引 → 混合检索 → 重排 → 引用编号”的链路正确性，不是语义模型效果。真实语义基线必须在配置 `DASHSCOPE_API_KEY` 的真机上重跑，报告 `embedding.mode=real`；mock 向量是词面哈希，不能冒充语义能力。越界拒答率靠“重排最低相关度阈值”实现，真实 gte-rerank 下阈值需要重新标定。

### 2.3 真机待验证项（`scripts/verify-m5.ps1`）

| 检查 | 说明 |
| --- | --- |
| Java/Python/Qdrant 健康 | `/actuator/health`、`/health`、`:6333/collections`、`/internal/health` |
| M5-02 四类文档 | shop/blog/comment/faq 分页拉取均非空；无令牌 401 |
| scope | 只读令牌写状态 403；非法 contentHash 400 |
| 全量重建 | `<base>_next_<ts>` 集合生成、点数 > 0、别名切换、旧集合保留 |
| 修改同步 | 真实修改店铺名 → 30 秒内 `tb_rag_document.updated_at` 推进，随后恢复原名 |
| 删除同步 | FAQ 删除事件 → `status=0`、向量点数下降 → 重新 UPSERT 恢复 |
| 评测 | 真实 Qdrant（有 Key 时真实 embedding）跑 60 条 |
| 回归 | `pytest` 全量 |

Qdrant 不可用的关键词回落由单测覆盖（`test_rag_retriever.py::test_qdrant_failure_falls_back_to_keyword_index`）；真机脚本未强制停容器，避免打断其他验收。

### 2.4 首轮真机验证（2026-12-09）与修复

首轮 `verify-m5.ps1` 结果 `PASS=12 / FAIL=8`。逐项定位后确认不是同一类问题，修复如下：

| 现象 | 根因 | 修复 |
| --- | --- | --- |
| `RAG stats points=-1`，重建 502 Bad Gateway | 本机系统代理劫持了回环地址，Python 的 Qdrant HTTP 客户端走了代理 | `AsyncQdrantClient(..., trust_env=False)`；`/internal/health` 本来就用了 `trust_env=False`，所以出现“探活 up、客户端 502”的假象 |
| 非法 contentHash 未被拒绝（实际 500） | `InternalApiExceptionAdvice` 只绑定 `InternalAgentController`，新加的 `InternalRagController` 异常落到全局处理 | `assignableTypes` 增加 `InternalRagController`，`INVALID_ARGUMENT` 恢复 400 |
| 批量状态回写单条请求行为不稳定 | PowerShell 5.1 `ConvertTo-Json` 把单元素数组折叠成对象 | 脚本改为显式 JSON；Java DTO 加 `ACCEPT_SINGLE_VALUE_AS_ARRAY` 兜底 |
| comment 文档为空 | 源库 `tb_blog_comments` 没有正常状态评论（`commentGroups=0`），不是 SQL 坏了；同时原 SQL 要求 `status=0`，NULL 会被漏掉 | SQL 改为 `COALESCE(c.status, 0) = 0`；新增 `source-counts` 与仅管理端可用的验收评论创建/删除接口，脚本取证后自动清理 |
| 店铺变更 404 | 脚本走 Nginx 8080，而本轮 Nginx reload 失败（`OpenEvent Global\ngx_reload_4000`） | 验收改走 Java 8081；Nginx reload 属于环境问题，与本链路无关 |
| 删除后 status/points 未变化、恢复“假 PASS” | 索引链路被 502 卡住；脚本固定等待 3 秒且恢复后不校验 | 改为轮询 30 秒并分别断言 `status=0/1` 与点数下降/恢复 |
| pytest 缺失 | `start-hmdp.ps1` 只安装运行依赖（`pip install -e .`），没有 dev extras | verify 脚本检测到缺 pytest 时自动安装 `pytest`/`pytest-asyncio` |
| `points=-1` 仍 PASS | 健康检查只打印不判失败 | `points < 0` 直接 FAIL，并提示代理问题 |

修复后沙箱复核：Java **126**、Python 88、离线评测指标不变。真机需重新执行 `start-hmdp.ps1 -Rebuild` 载入新代码后重跑 `verify-m5.ps1`。

### 2.5 第二轮真机验证（2026-12-09 16:16）与修复

第二轮 `PASS=22 / FAIL=6`，剩余失败集中在“内容变更同步”一条链上。查看 `target/logs/hmdp.log` 后定位到两个新根因：

| 现象 | 根因 | 修复 |
| --- | --- | --- |
| 所有 `/admin/agent/rag/**` 调用都“成功”但没有效果；`verify/comment` 返回 `id=0`、`documents` 返回空、`sync` 不触发 MQ | 项目用 `javac` 编译时没有 `-parameters`，新控制器的 `@RequestParam` 又没写显式 name，Spring 报 `Name for argument ... not specified`；`WebExceptionAdvice` 把它包装成 HTTP 200 + `success=false`，脚本当成成功 | 所有新接口补显式 `@RequestParam("...")`；`pom.xml` 增加 `<parameters>true</parameters>`，`start-hmdp.ps1` 的 javac 增加 `-parameters`（系统性修复，避免其他控制器再踩）；脚本对 `success=false` 一律抛错 |
| 修改店铺返回 400：`Invalid UTF-8 middle byte 0x5c` | PowerShell 5.1 把 `-Body` 字符串按非 UTF-8 发送，中文店名被 Jackson 拒绝 | 用 `[System.Text.Encoding]::UTF8.GetBytes($json)` 发送字节，并声明 `charset=utf-8` |
| pytest 被 `TerminatingError` 中断、只显示一行 Traceback | `$ErrorActionPreference="Stop"` 会把原生进程的 stderr 当终止错误；且 `$pytestText[-10..-1]` 实际切的是字符串字符 | pytest 调用前后临时切换为 `Continue`，失败时打印最后 40 行；pip 安装输出不再静默 |

修复后 `mvn test` 126 项通过。真机需再次 `-Rebuild` 并重跑，重点观察：`comment 文档分页拉取`、`修改店铺后 30 秒内索引状态更新`、`删除事件后状态置 0`、`Python 单测通过`。

### 2.6 第三轮真机验证（2026-12-09 16:40）

第三轮 `PASS=25 / FAIL=1 / SKIP=1`（SKIP 是首次重建没有旧集合，属预期）。只剩“修改店铺后 30 秒内未看到索引更新”。

查 SQL 日志后确认：店铺更新、MQ 消费、Python 拉取、状态回写全部成功，但 `tb_rag_document` 的 `UPDATE` 语句是：

```sql
UPDATE tb_rag_document SET ..., updated_at=2026-12-09T16:15:06.738 WHERE id=1
```

`updateById(entity)` 把查询出来的旧 `updated_at` 一起写进 SET，覆盖了 MySQL 的 `ON UPDATE CURRENT_TIMESTAMP(3)`，所以状态回写时间永远停在第一次索引的时刻。改为 `UpdateWrapper` 只 set `content_hash/version/chunk_count/status`，让数据库自己刷新 `updated_at`。

这是“轮询时间戳”的经典坑：**用实体全量更新会带上只读/审计字段**。修复后 `mvn test` 126 项通过，第四轮重跑把最后一项转绿。

### 2.7 第四轮真机验证（2026-12-09 16:46）：G5 通过

`verify-m5.ps1` 结果 **PASS=28 / FAIL=0 / SKIP=0**，日志 `docs/evidence/m5-verify-20261209-164647.log`。关键证据：

| 检查 | 结果 |
| --- | --- |
| 四类文档取数 | shop 14 / blog 4 / faq 10；comment 在临时验收评论创建后 total=1，取证后删除 |
| 权限 fail-closed | 无令牌 401、只读令牌写状态 403、非法 contentHash 400 |
| 全量重建 | `hmdp_knowledge_v3_1024_next_<ts>`，32 点 / 29 文档；别名切换成功；旧集合 `hmdp_knowledge_v3_1024_next` 保留 |
| 索引数量 | shop=14 blog=4 comment=1 faq=10，与源数据一致 |
| 修改同步 | 修改店铺后在 30 秒内索引状态更新（sourceId=1） |
| 删除/恢复 | FAQ 删除后 status=0、点数 32→31；重新 UPSERT 后 status=1、点数恢复 32 |
| 评测 | Recall@5 0.9792、引用准确率 0.9792、P95 15.28ms、越界拒答率 0.9167（`m5-eval-20261209-164647.json`） |
| Python 单测 | 真机 venv 运行 exit=0 |

**G5 判定**：功能、权限、同步、删除、重建、回滚与指标脚本全部通过，M5 关闭，允许开 M6。评测仍是 `embedding=mock` 的链路基线；面试前需在 `%USERPROFILE%\.hmdp\hmdp.env` 填 `DASHSCOPE_API_KEY` 后重跑 eval，报告 `embedding=real` 才能引用“语义效果”。该遗留项不阻塞 M6。

## 3. 代码落点

**Java**

- `src/main/resources/db/migration/V8__m5_rag.sql`
- `entity/RagDocument.java`、`RagFaq.java`；`mapper/RagDocumentMapper.java`（含评论聚合查询）、`RagFaqMapper.java`
- `internal/rag/InternalRagService.java`：四类文档规范化、分页、单文档
- `internal/rag/RagDocumentStatusService.java`：状态回写校验与幂等 upsert
- `internal/api/InternalRagController.java`：`/internal/agent/rag/**`
- `internal/rag/ContentChangePublisher.java`、`RagSyncClient.java`、`AdminRagController.java`
- `mq/event/payload/ContentChangedEvent.java`、`mq/consumer/ContentChangeConsumer.java`
- `internal/auth/DelegationTokenCodec.java`：新增 `rag:sync` scope
- `service/impl/ShopServiceImpl.java`、`controller/BlogController.java`：内容变更生产点

**Python（`agent/app`）**

- `rag/chunker.py`、`sparse.py`、`ingest.py`、`retriever.py`、`rerank.py`、`context.py`、`keyword_index.py`、`service.py`
- `clients/embedding.py`、`clients/qdrant.py`
- `api/internal.py`：`/internal/rag/sync|rebuild|stats`
- `graph/nodes.py`、`build.py`、`state.py`、`prompts.py`、`clients/llm.py`：KNOWLEDGE 检索节点、`sources` 事件、引用生成
- `services/chat_service.py`、`main.py`：RAG 装配与生命周期
- `scripts/gen_eval_fixture.py`、`scripts/eval_rag.py`、`evals/corpus_m5.json`、`evals/golden_m5.jsonl`

**脚本**

- `scripts/verify-m5.ps1`、`scripts/rebuild-rag.ps1`、`scripts/rollback-rag.ps1`
- `config/hmdp.env.example`：Qdrant/RAG 配置段；`.gitignore`：`.rag-*` 缓存

## 4. 关键链路

**增量同步**：店铺新增/修改或博客发布 → `CONTENT_CHANGED`（异步，不阻塞主流程）→ `hmdp-index-consumer` → Java 签发服务令牌（`sub=0`，`tools:read + rag:sync`）→ `POST /internal/rag/sync`（HMAC）→ Python 调 M5-02 单文档接口 → 切分/embedding/先删旧点后写新点 → 回写 `tb_rag_document`。调用失败抛异常由 M1 消费基座重试，超限进死信。

**在线检索**：KNOWLEDGE 意图 → `retrieve_knowledge`（2.5s 超时）→ dense Top40 + sparse Top40 → RRF Top20 → 重排 Top6 → 阈值过滤 → `build_context` 编号 → `sources` 事件 → compose 提示词要求逐句 `[n]` 引用；无文档时直接回答“暂时没有查到”。

**全量重建**：`GET /admin/agent/rag/rebuild` 触发 → Python 分页拉取四类文档 → 新建 `<base>_next_<timestamp>` → 校验点数 > 0 → `update_collection_aliases` 一次请求内删旧建新 → 旧集合保留。集合名带时间戳，避免固定 `_next` 在某次重建中正被别名指向、`recreate` 时把线上集合删掉。回滚只切别名，不动数据。

## 5. 已知边界与风险

1. **BM25 增量漂移**：df 只增不减，长期运行 IDF 会偏移；每晚重建重置。M7 可改为定时重算或落 Redis。
2. **评论写路径缺失**：原项目没有评论创建接口，评论变更通过管理端 `/admin/agent/rag/sync` 触发验收；M6 增加评论写入时补生产点。
3. **消费端 HTTP 在事务内**：继承 M1 基座后，`handle()` 在数据库事务中调用 Python，同步慢会拉长事务；重建走管理端不经过 MQ，影响可控。M7 集成测试覆盖长事务与死信重放。
4. **mock 评测的边界**：离线指标只证明管道；真实语义效果、真实 gte-rerank 阈值、真实评论聚合 SQL 都需真机数据复核。
5. **local Qdrant 不支持 payload 索引**：沙箱过滤逻辑可用但性能不代表线上；线上过滤先在 payload 索引上裁剪再向量检索。
6. **聊天页尚未渲染 sources 胶囊**：M5 只输出 `sources` 事件，前端来源卡片随 M6-10 完整聊天页实现；当前引用编号已在文本中可见。
7. **首字延迟**：检索节点最多 2.5s，重排 500ms；M4 的规则快路径 + 工具结果开场不变。知识问题首字会比工具问题慢，真机需在 M4 回归脚本中补充知识类问题的首字统计（M6 一起做）。
8. **重建内存占用**：全量重建先把所有文档与点载入内存再分批写 Qdrant；万级以内没问题，10^5 级语料应改成流式重建。embedding 缓存已改为整批落盘一次，但底层仍是单 JSON 文件，超大语料需换 SQLite/Redis。

## 6. 真机执行清单

```powershell
# 1. 启动（若 Qdrant 未起）
docker compose -f docker-compose.infra.yml up -d qdrant

# 2. 编译 + 重建依赖 classpath（验证脚本需要）
mvn -q -DskipTests compile
mvn -q dependency:build-classpath "-Dmdep.outputFile=target\run-classpath.txt"

# 3. 启动 Java/Python（会执行 V8 迁移并在 Python 启动时确保集合/别名）
powershell -ExecutionPolicy Bypass -File .\start-hmdp.ps1

# 4. 验收
powershell -ExecutionPolicy Bypass -File .\scripts\verify-m5.ps1

# 5. 需要单独重建/回滚时
powershell -ExecutionPolicy Bypass -File .\scripts\rebuild-rag.ps1
powershell -ExecutionPolicy Bypass -File .\scripts\rollback-rag.ps1 -Collection hmdp_knowledge_v3_1024
```

首次重建前集合为空，`/internal/rag/stats` 的 `points=0` 属正常；执行 rebuild 后应为全部块数。

## 7. 面试讲解要点

- **为什么 Python 不直接消费 MQ**：Python 的 RocketMQ 客户端生态不成熟，消费位点/重试/死信难控；Java 消费、Python 做幂等索引，边界清晰。
- **为什么索引状态表由 Java 拥有**：Python 不持有数据库凭证；状态回写接口让“谁索引了什么”可审计、可查。
- **为什么点 ID 带 version 还要先删**：version 变化会换 ID，不删旧点会双版本共存；先删后写保证“删除后检索不到”与重复事件不重复索引。
- **为什么 RRF 不归一化**：稠密与稀疏分数量纲不同，RRF 只用排名，工程上最稳；重排失败还能退回 RRF 顺序。
- **为什么要有最低相关度阈值**：向量库永远返回 TopN，没有阈值时越界问题也会“有引用地编”；阈值让“没查到”成为可解释路径。
- **指标怎么说**：先报口径（mock 链路 vs real 语义），再报数字；被追问召回不足时按“过滤过严 → 查询改写 → 切分 → embedding → 稀疏权重”排查，而不是直接换模型。
