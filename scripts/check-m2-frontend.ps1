<#
  前端 M2 证据检查：
  1. 仓库副本 frontend/hmdp/shop-detail.html 包含 202 轮询逻辑；
  2. 部署目录的 shop-detail.html 与仓库副本一致；
  3. 通过 Nginx 访问页面，返回内容包含 pollResult。

  说明：登录态下的“排队→成功”视觉截图需要人工在浏览器完成，
  本脚本只负责静态与 HTTP 层面的复核，并给出截图指引。

  用法：
    powershell -ExecutionPolicy Bypass -File .\scripts\check-m2-frontend.ps1
#>
param(
    [string]$BaseUrl = "http://127.0.0.1:8080",
    [string]$DeployPath = "D:\BaiduNetdiskDownload\nginx-1.18.0\html\hmdp\shop-detail.html"
)

$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $PSScriptRoot

$repoFile = Join-Path $Root "frontend\hmdp\shop-detail.html"
if (-not (Test-Path $repoFile)) { throw "缺少仓库副本：$repoFile" }

$repoContent = Get-Content $repoFile -Raw
# 页面通过 common.js 的 axios baseURL="/api"，因此源码里是 /voucher-order/...
if ($repoContent -match "pollResult" -and $repoContent -match "voucher-order/result/") {
    Write-Host "[PASS] 仓库副本包含 202 轮询逻辑" -ForegroundColor Green
} else {
    Write-Host "[FAIL] 仓库副本缺少 pollResult 或结果接口" -ForegroundColor Red
    exit 1
}

if (Test-Path $DeployPath) {
    $deployHash = (Get-FileHash $DeployPath -Algorithm SHA256).Hash
    $repoHash = (Get-FileHash $repoFile -Algorithm SHA256).Hash
    if ($deployHash -eq $repoHash) {
        Write-Host "[PASS] 部署文件与仓库副本一致" -ForegroundColor Green
    } else {
        Write-Host "[FAIL] 部署文件与仓库副本不一致，请把 frontend\hmdp\shop-detail.html 覆盖过去" -ForegroundColor Red
        exit 1
    }
} else {
    Write-Host "[WARN] 未找到部署文件：$DeployPath" -ForegroundColor Yellow
}

try {
    $page = Invoke-WebRequest -Uri "$BaseUrl/shop-detail.html?id=1" -UseBasicParsing -TimeoutSec 5
    if ($page.Content -match "pollResult") {
        Write-Host "[PASS] Nginx 返回的页面包含轮询逻辑" -ForegroundColor Green
    } else {
        Write-Host "[FAIL] Nginx 返回的页面不是最新版本，按 Ctrl+F5 或检查部署目录" -ForegroundColor Red
        exit 1
    }
} catch {
    Write-Host "[FAIL] 无法访问 $BaseUrl/shop-detail.html：$($_.Exception.Message)" -ForegroundColor Red
    exit 1
}

Write-Host ""
Write-Host "人工截图步骤（保存到 docs\evidence\m2-frontend-polling.png）：" -ForegroundColor Cyan
Write-Host "  1. 浏览器打开 $BaseUrl/login.html，用手机号登录（验证码在 target\logs\hmdp.log 的 DEBUG 日志）"
Write-Host "  2. 进入任意店铺详情，点击“限时抢购”"
Write-Host "  3. 截图应显示“已进入排队，正在确认结果...”，随后变为“抢购成功，订单id：...”"
