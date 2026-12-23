# M8-01 城觅（hm-dianping）5 分钟演示脚本与应急预案

> 对应设计文档：`docs/backend-agent-design.md` §10.5
> 配套脚本：`scripts/reset-demo.ps1`（一键数据重置）、`scripts/run-demo-m8.ps1`（3 轮连续自动化演练）
> 目标：5 分钟内完整展示 **「自然语言推荐 → RAG 带引用问答 → 写操作确认流（领券 + 秒杀）→ 异步排队落单 → 幂等重复点击与 traceId/requestId 排障」**，且每次演示前可一键复位，现场异常有清晰备用话术。

---

## 1. 演示前 30 秒准备（开场前必做）

```powershell
cd D:\BaiduNetdiskDownload\资料\hm-dianping

# 1) 确认服务健康（如未启动则执行 .\start-hmdp.ps1）
curl.exe -s http://127.0.0.1:8081/actuator/health
curl.exe -s http://127.0.0.1:8090/health

# 2) 一键重置演示数据（清空演示账号 13800138800 历史订单/领券/会话/偏好，重置秒杀券库存=50，确认 RAG 索引非空）
powershell -ExecutionPolicy Bypass -File .\scripts\reset-demo.ps1
```

建议提前打开三个窗口（分屏或快速切换）：
1. **浏览器（移动端视图 390×844）**：`http://localhost:8080/login.html`
2. **终端 1（日志追踪）**：实时 tail Java 日志（查看 `traceId` 与 `requestId`）
   ```powershell
   Get-Content target\logs\hmdp.log -Tail 20 -Wait
   ```
3. **终端 2（验证码 / 一致性核对）**：随时取登录验证码与查三方一致性。

---

## 2. 5 分钟现场演示剧本（按时间精确编排）

### 第 0:00 – 0:30 ｜ 步骤 1：登录与入口

- **页面操作**：
  1. 打开 `http://localhost:8080/login.html`，输入演示手机号 `13800138800`，点击「发送验证码」。
  2. 在终端取验证码（开发环境不接短信通道）：
     ```powershell
     redis-cli -h 127.0.0.1 -p 6379 GET login:code:13800138800
     ```
  3. 填入验证码登录，进入商铺列表页 / 店铺 1（103茶餐厅）详情页，点击 **「问助手」** 进入 `http://localhost:8080/chat.html`。
- **口述要点（20 秒）**：
  > “这是原黑马点评改造后的移动端界面。前端不直连 Python Agent，所有对话请求先经过 Nginx 8080（关闭 SSE buffering）到达 Java BFF 8081，由 Java 校验用户 JWT、会话归属与配额，再签发一张 5 分钟短期 RSA 委托令牌转发给内网 Python Agent。”

---

### 第 0:30 – 1:20 ｜ 步骤 2：推荐对话（工具调用状态 + 结构化卡片）

- **页面操作**：
  - 在聊天页输入并发送：`附近人均 120 以内的火锅`（或点击快捷提示）。
- **预期画面**：
  1. 底部状态条实时闪现 `tool_start`（“正在搜索附近店铺”）→ `tool_end`；
  2. 聊天区按到达顺序插入 **店铺卡片（`shop_list`）**（海底捞火锅、羊老三北派炭火锅等，展示评分、人均、商圈、「查看详情」「看优惠券」按钮）；
  3. 紧接着流式输出 `delta` 推荐说明（采用 `requestAnimationFrame` 批量追加，避免单 token 触发重排）。
- **口述要点（30 秒）**：
  > “Python 侧的 LangGraph 状态机先过输入防护和 Top 8 画像加载，再路由到工具规划节点调用 Java 内部工具 API `/internal/agent/shops/search`。注意这里的店铺卡片不是模型吐出来的 HTML，而是结构化 `card` 事件驱动前端固定组件渲染，既防 XSS 又保证数据 100% 来自 Java 业务库，且结果强制截断 Top 5、单工具上限 4KB。”

---

### 第 1:20 – 2:10 ｜ 步骤 3：RAG 招牌菜与探店评价（混合检索 + 可追溯引用）

- **页面操作**：
  - 在同一会话继续提问：`103茶餐厅有什么招牌菜和评价？`
- **预期画面**：
  1. 回答正文出现具体菜品与探店评价要点，并附 `[1]`、`[2]` 编号引用；
  2. 气泡下方渲染可点击的 **来源胶囊（`sources`）**，指向对应店铺与探店博客原文。
- **口述要点（35 秒）**：
  > “这类评价和菜品问题会路由到 `retrieve_knowledge` 节点：走 Qdrant 稠密向量（1024 维）+ jieba BM25 稀疏向量双路各召回 Top 40，RRF 融合 Top 20，再精排 Top 6，并用最低相关度阈值拦截越界编造。如果把问题换成‘杭州明天天气怎么样’，系统会直接走 `OUT_OF_SCOPE` 拒答，不会胡编引用。”

---

### 第 2:10 – 3:00 ｜ 步骤 4：领券确认流（LangGraph `interrupt()` + 密码学 Scope 隔离）

- **页面操作**：
  1. 发送：`帮我领券 1`（或在店铺 1 的优惠券卡片上点击「立即领取」）。
  2. 聊天区弹出橙色 **确认卡片（`confirm_card`）**，显示券名「50元代金券」、实付/抵扣金额、**120 秒倒计时**、「确认」「取消」按钮。
  3. 点击 **「确认」**（按钮立即禁用防连点）→ 流式返回 **领券结果卡片（`voucher_result`）**“已领取”。
- **口述要点（40 秒）**：
  > “这是写操作最核心的双重防线：第一轮 `/agent/chat` 时，Java BFF 签发的委托令牌只有 `tools:read + tools:profile`，**根本没有 `tools:write`**；Python 在 `confirm_write` 节点调用 LangGraph 的 `interrupt()` 挂起图状态并推送 `need_confirm`。只有用户点下确认、`/agent/chat/resume` 校验 `actionId` 归属、未过期（120s）且单次消费后，Java 才签发 `tools:write`；执行领券时再用同一个 `actionId` 作为 `Idempotency-Key`，确保绝不重复领券。”

---

### 第 3:00 – 4:00 ｜ 步骤 5：秒杀排队与结果查询（异步削峰 + 轮询落单）

- **页面操作**：
  1. 发送：`帮我秒杀券 <演示秒杀券ID>`（可在步骤 0 重置输出中查看 `seckillVoucherId`，或在店铺 1 券卡片直接点击「参与秒杀」）。
  2. 弹出确认卡片 → 点击 **「确认」**。
  3. 界面渲染 **订单状态卡片（`order_status`）**，先显示「排队中（`QUEUED`）」与 `requestId`，前端自动每 500ms 轮询 `GET /api/voucher-order/result/{requestId}`，1 秒内翻转为 **「抢购成功（`CREATED`）」** 并展示 `orderId`。
- **口述要点（40 秒）**：
  > “秒杀接单只做限流、时间窗缓存校验、Redis Lua 原子预扣和 RocketMQ 同步发送，接口直接返回 HTTP 202 和 `requestId`，不在请求线程里扣 MySQL。真正的扣库和落单由 `SeckillOrderConsumer` 在同一个数据库事务内完成消费幂等表插入 + `stock - 1 WHERE stock > 0` + 唯一约束落单，提交后再发一条 5 分钟延迟消息做超时自动取消。”

---

### 第 4:00 – 5:00 ｜ 步骤 6：重复点击秒杀幂等 + 日志 `requestId` / `traceId` 核对

- **页面操作 / 终端核对**：
  1. 在店铺详情页再次点击同一张秒杀券（或用终端对同一秒杀券再次 POST）：
     - 展示返回的是 **同一个 `requestId`**（`seckill:reqmap:{userId}:{voucherId}` 合并），不会重复扣库存、不会生成第二张订单。
  2. 切到终端，展示 Java 日志中的 `requestId` 与全链路 `traceId`，并执行三方一致性核对：
     ```powershell
     # 1) 按 requestId 在 Java 日志中检索接单 → 消费落单 → 重复拦截全轨迹
     Select-String -Path target\logs\hmdp.log -SimpleMatch "<requestId>" | Select-Object -Last 6

     # 2) 一键核对 MySQL 库存、有效订单数、Redis 库存、Redis 去重集合三方一致
     powershell -ExecutionPolicy Bypass -File .\scripts\verify-seckill.ps1 -VoucherId <seckillVoucherId>
     ```
- **口述收尾（30 秒）**：
  > “可以看到重复提交返回了完全相同的 `requestId`，数据库订单数、MySQL 剩余库存、Redis 剩余库存和去重集合四项严格一致。如果有任意一次请求失败，我们也能用响应头里的 `X-Trace-Id` 在 1 秒内把 Nginx、Java、MQ 和 Python 日志串起来。”

---

## 3. 自动化 3 连演示验收命令

在正式面试/答辩前，执行以下命令连续自动重置并跑通 3 轮全流程（每次不翻车）：

```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\run-demo-m8.ps1 -Repeat 3
```

---

## 4. 现场异常备用话术与应急预案（防翻车手册）

演示现场最怕网络、模型、Docker 或端口抖动。以下 6 种情况均已设计好**立刻可切换的预案 + 化险为夷的面试话术**：

| 序号 | 现场异常现象 | 10 秒应急动作 | 面试加分话术（把故障转成设计验证） |
| :--- | :--- | :--- | :--- |
| **E1** | **DeepSeek API 超时或外网波动** | 1. 保持冷静等待系统自动重试一次并走模板降级卡片；<br>2. 如网络持续不可用，切 `LLM_MODE=mock` 重启 Python（5 秒恢复）。 | “正好触发了我们 M7 演练过的 **F7 LLM 超时降级**：系统不会直接报 500，而是超时重试一次后用工具结果+规则模板兜底，且业务 API 完全不受影响。我们专门做了 Mock/Real 双模式确保无网可演示。” |
| **E2** | **Qdrant 容器异常或未就绪** | 无需中断演示，直接继续提问 RAG 问题，观察系统自动走 `keyword-fallback`。 | “这里正好可以看到 **F5 Qdrant 故障降级**：当向量库不可用时，检索层自动切到本地倒排关键词索引并标注降级来源，不报错、不编造。” |
| **E3** | **RocketMQ Broker 不可用，秒杀返回 503** | 展示前端 503 提示，并查 Redis 库存未少卖；随后 `docker compose -f docker-compose.infra.yml up -d` 恢复。 | “这正是 **F3 停 Broker 故障演练**：`MessageProducer` 识别出连接拒绝属于确定未入队 `SEND_FAILED`，立即原子回补 Redis 库存并删除 `reqmap`，前端明确提示稍后重试，绝不假装排队成功。” |
| **E4** | **确认卡片超过 120 秒点确认报 410，或手快连点报 409** | 直接把 410/409 提示给面试官看，然后重新发起一次领券即可。 | “这个提示恰好验证了 **F9/F10**：`actionId` 绑定用户与会话、120 秒过期返回 410，单次消费后重放返回 409 `ACTION_CONFLICT`，彻底防重放。” |
| **E5** | **Windows 重启后 8080/8081/8090 被 WinNAT 占用** | 立刻使用备用端口启动：`.\start-hmdp.ps1 -JavaPort 18081 -AgentPort 18090 -SkipNginx`，或管理员执行 `net stop winnat ; net start winnat`。 | “这是 Windows Hyper-V/WinNAT 动态端口保留的真实坑，我们在 M6 时已经在 `start-hmdp.ps1` 里做了 `Test-PortExcludedByWinNat` 启动前预检和一键换端口参数。” |
| **E6** | **前端浏览器页面缓存导致样式/脚本老旧** | 浏览器按 `Ctrl + F5` 强刷，或直接展示 `scripts/run-demo-m8.ps1` 终端实跑 + 证据日志 `docs/evidence/m8-demo-3runs-*.log`。 | “静态页面由 Nginx 托管，如果浏览器缓存旧脚本强刷即可；我们同时把 6 步全流程固化成了自动化演练脚本，可以现场跑一遍端到端验证。” |
