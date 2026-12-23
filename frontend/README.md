# 前端源码副本

仓库里的前端不是构建产物，而是直接由 Nginx 托管的静态文件。当前 Nginx 目录在仓库外：

- 运行目录：`D:\BaiduNetdiskDownload\nginx-1.18.0\html\hmdp`
- 仓库副本：`frontend/hmdp/`

## 已修改 / 新增的文件

- `shop-detail.html`（M2 / M4）：秒杀按钮收到 202 后每 500ms 轮询
  `GET /api/voucher-order/result/{requestId}`，终态停止，503/429 分别提示；新增“问助手”入口跳转至 `chat.html`。
- `chat.html`（M4 / M6）：C 端探店助手完整聊天页，原生 JS + `fetch` 流式解析 SSE（`meta`/`tool_start`/`tool_end`/`card`/`sources`/`need_confirm`/`delta`/`done`/`error`），支持店铺/券/订单/来源/确认（120s 倒计时）五类卡片、停止生成（`AbortController`）、赞/踩反馈、历史会话切换与删除、个人偏好查看与清空、320px 移动端适配。

## 部署方式

把 `frontend/hmdp/` 下的页面覆盖到 Nginx 静态目录（或运行 `scripts/apply-m4-nginx.ps1`）：

```
D:\BaiduNetdiskDownload\nginx-1.18.0\html\hmdp\shop-detail.html
D:\BaiduNetdiskDownload\nginx-1.18.0\html\hmdp\chat.html
```

Nginx 配置需要包含：

- `/api` 反向代理到 `127.0.0.1:8081`
- `/api/voucher-order/stream/` 与 `/api/agent/chat` 单独关闭 `proxy_buffering`（SSE 流式输出）
- `X-Trace-Id` 透传

参考 `infra/nginx/hmdp-trace.conf`、`infra/nginx/hmdp-agent-sse.conf` 与本机 `conf/nginx.conf`。

## 说明

- 只把改动过的页面放进仓库，不复制第三方 `vue.js/axios.min.js/element.js`；
- 生产化时应改成前端构建流程，当前演示项目保持原生 JS + Nginx 静态托管。
