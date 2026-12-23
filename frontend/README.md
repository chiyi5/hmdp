# 前端源码与部署说明

本项目前端保持轻量化设计，由 Nginx 直接托管静态页面并反代 `/api` 与 SSE 流式接口，不引入额外前端构建链。

## 目录结构

- `frontend/hmdp/`（入库）：本项目新增与改造的页面副本
  - `shop-detail.html`（M2 / M4）：秒杀按钮收到 `202 Accepted` 后每 500ms 轮询 `GET /api/voucher-order/result/{requestId}`，终态停止；右下角新增“问助手”入口跳转至 `chat.html`。
  - `chat.html`（M4 / M6）：C 端探店助手完整聊天页，原生 JS + `fetch` 流式解析 SSE（`meta`/`tool_start`/`tool_end`/`card`/`sources`/`need_confirm`/`delta`/`done`/`error`），支持店铺/券/订单/来源/确认（120s 倒计时）五类卡片、停止生成（`AbortController`）、赞/踩反馈、历史会话切换与删除、个人偏好查看与清空、320px 移动端适配。
- `frontend/nginx.conf`（入库）：本机演示用完整 Nginx 配置，已集成静态资源托管、`/api` 反代、`X-Trace-Id` 透传以及 `/api/agent/chat` 与 `/api/voucher-order/stream/` 关闭 `proxy_buffering`。
- `frontend/nginx-1.18.0/`（**本地放置，已由 `.gitignore` 忽略不入库**）：黑马点评原版第三方静态资源包（含 `vue.js`、`axios.min.js`、`element.js` 与原版页面/图片），用于本机演示时与 `frontend/hmdp/` 合并。

## 启动与部署方式（Windows）

1. 将黑马点评原版前端包解压至 `frontend/nginx-1.18.0/`（确保存在 `frontend/nginx-1.18.0/html/hmdp/js/vue.js`）。
2. 首次部署执行一次登录页双 Token 适配补丁（修改 `login.html` 与 `js/common.js`，自动保留 `.bak` 备份）：

```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\local\fix-login.ps1 -NginxHome ".\frontend\nginx-1.18.0"
```

3. 使用一键前端启动脚本启动 Nginx（默认自动合并 `frontend/nginx-1.18.0/html/hmdp`、`frontend/hmdp` 与 `frontend/nginx.conf`，并部署到纯英文路径 `%USERPROFILE%\.hmdp\nginx-*` 下运行，避免 Windows 版 Nginx 遇到中文路径报错）：

```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\local\start-web.ps1
# 停止前端 Nginx
powershell -ExecutionPolicy Bypass -File .\scripts\local\start-web.ps1 -Stop
```

## Nginx 关键配置参考

若需接入外部已有的 Nginx 实例，关键配置片段（`X-Trace-Id` 透传、SSE 关闭缓冲）可参考：
- `infra/nginx/hmdp-trace.conf`
- `infra/nginx/hmdp-agent-sse.conf`
- `frontend/nginx.conf`（完整配置）

## 说明

- 仓库仅跟踪本项目改造过的页面与配置，不提交第三方静态包（`frontend/nginx-1.18.0/` 已在 `.gitignore` 排除）；
- 生产化时建议迁移至标准前端构建与 CDN 托管流程。
