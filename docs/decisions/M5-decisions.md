# M5 决策记录（RAG）

日期：2026-11-24
范围：M5-01 ~ M5-13

## D-M5-01 文档来源与聚合口径

- `shop`：一条店铺一个文档，正文由 Java 拼名称、品类/商圈/地址、人均、评分、营业时间、销量/评价数。
- `blog`：一篇博文一个文档；标题 + 正文 + 关联店铺。
- `comment`：按店铺聚合，`source_id = shopId`；Java 一次返回最多 100 条评论，Python 每 20 条切块。
- `faq`：新增 `tb_rag_faq`，一问一答一个文档。
- 所有文档由 Java 附带 `meta.title/city/shop_id/type_id/avg_price/score/category`，Python 不再回查业务表。

**Why**：Comment 若按单条评论做 source，增量同步与删除粒度会碎到无法维护；按店铺聚合与“20 条一块”一致。
**How to apply**：新增文档类型时先定义 `doc_type + source_id` 的唯一语义，再改 M5-02 与切分器。

## D-M5-02 在 M5-02 批量接口之外增加单文档接口

`GET /internal/agent/rag/docs/{docType}/{sourceId}` 用于增量同步，避免为一个变更翻页扫全表；批量接口仍按计划保留，供全量重建使用。单文档不存在返回 404，Python 按删除处理。

**Why**：`CONTENT_CHANGED` 只带 `docType + sourceId`，批量接口无法按 sourceId 过滤；若给批量接口加 filter 会破坏“分页 + 更新时间”语义。
**How to apply**：验收脚本与 Python 增量同步都用单文档接口；批量接口只用于 rebuild 与全量校验。

## D-M5-03 `tb_rag_document` 由 Java 独占写，索引任务使用服务令牌

Python 不直连数据库。Java 消费 `CONTENT_CHANGED` 时签发 `sub=0`、`sessionId=rag-service`、scope 为 `tools:read + rag:sync` 的短时委托令牌，随 `/internal/rag/sync` 请求体传给 Python；Python 用它回调 M5-02 取数与状态回写。

**Why**：用户令牌不能用于后台索引（没有用户上下文，且 TTL 短）；新增独立服务令牌比共享数据库凭证更可控，审计也能记录 `userId=0`。
**How to apply**：`rag:sync` 只授予服务令牌，普通会话令牌的 scope 白名单不含它；`/internal/agent/rag/docs/status` 与 `/status` 都要求该 scope。

## D-M5-04 Embedding / 重排的三种模式与缓存

- `EMBEDDING_MODE=auto`：有 `DASHSCOPE_API_KEY` 走 `text-embedding-v3`，否则使用确定性哈希向量（`mock-hash-1024`）。
- `RERANK_MODE=auto`：有 Key 走 `gte-rerank`，否则按查询词覆盖率打分。
- Mock 只用于离线验证与 CI，报告必须标注 `embedding=mock`，不能当作真实语义效果。
- 缓存键 = `sha256(model|text_type|text)`；默认写本地文件，配置 `EMBEDDING_CACHE_REDIS_URL` 后优先 Redis（TTL 30 天）。设计文档写的是 Redis，这里把文件缓存作为无 Redis 环境的兜底，接口一致。

**Why**：沙箱与 CI 没有 Key/Redis；如果强依赖外部服务，M5 的所有单测与离线评测都无法复现。
**How to apply**：真机评测必须用 `EMBEDDING_MODE=auto` 且配置 Key，报告 `config.embedding.mode=real` 才算语义基线；mock 结果只能说明链路正确。

## D-M5-05 Qdrant 双形态与 payload 类型修正

- `QDRANT_MODE=remote` 连 Docker Qdrant；`local` 使用 qdrant-client 进程内模式（`:memory:`），两者都执行真实 HNSW/稀疏/融合查询。
- `type_id` payload 索引由设计文档的 keyword 改为 integer：正文里 `type_id` 是数字，keyword 索引会匹配不到。
- `updated_at` 统一补 `+08:00` 时区后写入，满足 Qdrant datetime 索引格式。

**Why**：类型不一致是“过滤条件永远 0 结果”的典型来源；本地模式让沙箱也能验证真实检索引擎而不是 mock 掉 Qdrant。
**How to apply**：新增 payload 字段时先确定值类型再建索引；local 模式不支持 payload 索引，过滤仍可用但性能不代表线上。

## D-M5-06 索引幂等：先删旧点，再写新点

点 ID = `uuid5(doc_type:source_id:chunk_no:version)`；同一 source 重新索引前按 `doc_type+source_id` 删除旧点；内容 SHA-256 未变时跳过 embedding（仍回写状态与版本）。

**Why**：版本变化会改变 ID，不删旧点会留下“同一文档两套版本”，检索出现重复与过期内容；hash 跳过避免重复调用 embedding 产生费用。
**How to apply**：任何写路径都必须走 `RagIndexer.sync`，不要直接在别处 upsert；删除先删向量再删关键词索引，最后回写 status=0。

## D-M5-07 Qdrant 不可用时回落本地关键词索引

索引阶段同步写一份本地 JSON 关键词索引（块文本 + 元数据）。Qdrant 异常时 `RagRetriever` 用 jieba 词覆盖率打分返回结果，`source=keyword-fallback` 透传到 `sources` 事件。

**Why**：Gate G5 要求“Qdrant 不可用不直接报错”；只靠 Qdrant 的话，一次容器重启就会让知识问答整体 500。
**How to apply**：回落结果不参与语义评测；前端看到 `source=keyword-fallback` 可提示“未使用语义检索”。

## D-M5-08 最低相关度阈值

重排成功后，低于 `RAG_MIN_RELEVANCE`（默认 0.05）的文档全部丢弃；重排失败或超时则保留 RRF 顺序，不套用阈值（RRF 分数与重排分数不同量纲）。

**Why**：向量检索永远会返回 TopN，没有阈值时“今天天气”也能召回一堆店铺并生成有引用但无依据的回答；阈值让“没查到”成为正常路径。
**How to apply**：调阈值只看离线评测的越界拒答率与 Recall 的平衡；真实 gte-rerank 分数范围与 mock 不同，切到 real 后需重新标定。

## D-M5-09 全量重建与回滚

重建写入 `<base>_next_<timestamp>`，校验点数 > 0 后一次 `update_collection_aliases` 完成“删旧别名 + 建新别名”；旧集合保留。集合名带时间戳是为了避免固定 `_next` 在重复重建时正被别名指向、`recreate` 把线上集合删掉。`scripts/rebuild-rag.ps1` 触发，`scripts/rollback-rag.ps1` 把别名切回旧集合。

**Why**：分两步删/建别名会有查询落空窗口；保留旧集合才能在 embedding 模型或切分策略回退时快速恢复。
**How to apply**：重建期间线上查询仍走旧别名；重建失败不要切别名，直接保留旧集合并告警。

## D-M5-10 评测口径

- 语料：仓库内合成 48 篇文档（12 店 + 12 博客 + 12 组评价 + 12 FAQ），用于可复现的链路评测。
- 问题：60 条黄金问题，五类各 12 条；越界问题不计入 Recall，单独统计拒答率。
- 指标：Recall@5、MRR、nDCG@10 使用二元相关性；引用准确率 = 期望文档出现在 `sources` 中的比例，并检查 `[n]` 与 `sources[n-1]` 一一对应。
- 阈值：Recall@5 ≥ 0.80、引用准确率 ≥ 0.95、检索 P95 < 300ms。
- 真实语义基线必须在配置 DashScope Key 的真机上重跑，报告 `embedding=real`；合成语料上的 mock 结果只证明管道与指标脚本可用，不代表线上效果。
- “回答忠实度”需要 LLM 评审，M5 不伪造该指标，留到 M7/M8 人工抽检。

**Why**：没有 Key 时强行给“语义效果”数字会误导面试官；把 mock 与 real 口径分开，问题可被追问。
**How to apply**：汇报时先说是哪套 embedding；若只有 mock，明确说“链路指标，不是语义质量指标”。

## D-M5-11 已知限制与后续

- BM25 的 df 在增量索引时只增不减，长期运行会漂移；每晚重建会重置。M7 可把 df 落到 Redis 或改为定时重算。
- 评论写接口目前不存在（原项目只有评论表）；`CONTENT_CHANGED` 的评论删除/修改通过管理端 `/admin/agent/rag/sync` 触发验收，M6 增加评论写入时补生产点。
- 只有 `KNOWLEDGE` 意图走检索；推荐/详情仍靠工具。若后续要让推荐也带评价摘要，需要把检索节点接到工具结果之后，并重新评估上下文预算。
- 消费端在数据库事务内做 HTTP 调用（继承 M1 消费基座），同步慢会占用事务；重建/大批量索引时应改为异步任务或缩短超时。M7 集成测试覆盖。
- Qdrant 容器重启后的恢复、别名与集合一致性由 `verify-m5.ps1` 真机验证；沙箱只能验证本地引擎。
- 全量重建目前把全部文档与点放在内存中再分批写 Qdrant；万级以内可接受，10^5 级语料应改为“拉一页 → 切分/嵌入 → 写一页”的流式重建，避免内存峰值。embedding 缓存已改为整批落盘一次，但缓存文件仍是单 JSON，超大语料应换 SQLite/Redis。

## D-M5-12 真机兼容性修正（2026-12-09）

- **回环地址绕过系统代理**：Python 的 Qdrant 客户端加 `trust_env=False`。本机代理会把 `127.0.0.1:6333` 也劫持，表现为探活正常但 SDK 调用 502；不能靠“health 是 up”推断客户端可用。
- **内部异常映射覆盖到全部内部控制器**：`InternalApiExceptionAdvice` 的 `assignableTypes` 同时包含 `InternalAgentController` 与 `InternalRagController`，否则参数非法会变成全局 500，调用方无法区分“重试”与“改参数”。
- **单值数组兼容**：`RagDocStatusBatch.items` 加 `ACCEPT_SINGLE_VALUE_AS_ARRAY`，验收脚本同时改为显式 JSON；PowerShell 5.1 的 `ConvertTo-Json` 单元素数组折叠是长期坑。
- **评论验收数据**：源库可能没有评论。新增 `GET /admin/agent/rag/source-counts` 区分“没数据”与“链路坏”，并提供 `POST/DELETE /admin/agent/rag/verify/comment`（仅 ADMIN_TOKEN，创建后由脚本清理）来验证评论的 MQ → 索引链路；SQL 放宽 `COALESCE(status,0)=0` 兼容 NULL。
- **验收不走 Nginx**：店铺变更验证直接调 Java 8081。Nginx reload 在 Windows 上可能因全局事件名失败，验收脚本不应把 BFF 的可用性混入 RAG 链路判断。
- **编译保留参数名**：`start-hmdp.ps1` 的 javac 增加 `-parameters`，Maven 增加 `<parameters>true</parameters>`。Spring MVC 的 `@RequestParam` 未写 name 时依赖它；缺失时表现为 HTTP 200 + `success=false` 的“参数错误”，脚本若不检查 `success` 会误判为成功。新接口仍显式写参数名，编译设置只作兜底。
- **PowerShell 发 JSON 用 UTF-8 字节**：`Invoke-RestMethod -Body` 传字符串时，中文可能被按非 UTF-8 编码发送，Jackson 报 `Invalid UTF-8 middle byte`；统一 `[System.Text.Encoding]::UTF8.GetBytes()` + `charset=utf-8`。
- **原生 stderr 与 `$ErrorActionPreference=Stop` 冲突**：pytest/pip 往 stderr 写内容会被 PowerShell 当成终止错误；调用前后临时切换为 `Continue`，失败时保留 exit code 与最后 40 行输出。
- **状态回写不要用实体全量更新**：`updateById(entity)` 会把旧的 `updated_at` 写进 SET，覆盖 MySQL 的 `ON UPDATE CURRENT_TIMESTAMP`，导致审计时间与增量轮询失真；`tb_rag_document` 的上改用 `UpdateWrapper` 只 set 业务字段。
