<#
  启动前端：Nginx 托管页面，并把 /api 转发给 Java(8081)
  页面 = frontend\nginx-1.18.0\html\hmdp（黑马点评页面，已适配本项目的登录）
       + frontend\hmdp（本项目的店铺详情和 AI 助手页）；改完页面再跑一次就生效

  powershell -ExecutionPolicy Bypass -File .\scripts\local\start-web.ps1
  powershell -ExecutionPolicy Bypass -File .\scripts\local\start-web.ps1 -Stop
#>
param(
    [string]$Pack = "",
    [string]$Version = "1.30.9",
    [switch]$Stop
)

$Root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
if (-not $Pack) { $Pack = Join-Path $Root "frontend\nginx-1.18.0\html\hmdp" }
$HomeDir = Join-Path $env:USERPROFILE ".hmdp"
# 放在用户目录：Windows 版 Nginx 不支持中文路径
$NginxDir = Join-Path $HomeDir "nginx-$Version"
$Exe = Join-Path $NginxDir "nginx.exe"
$Site = Join-Path $NginxDir "html\hmdp"

function Fail([string]$Message) {
    Write-Host "[失败] $Message" -ForegroundColor Red
    exit 1
}

function Get-OurNginx { @(Get-Process nginx -ErrorAction SilentlyContinue | Where-Object { $_.Path -eq $Exe }) }

if ($Stop) {
    Get-OurNginx | Stop-Process -Force
    Write-Host "Nginx 已停止" -ForegroundColor Green
    exit 0
}

if (-not (Test-Path $Exe)) {
    Write-Host "== 从 nginx.org 下载 Nginx $Version（约 2MB）==" -ForegroundColor Cyan
    New-Item -ItemType Directory -Force -Path $HomeDir | Out-Null
    $zip = Join-Path $HomeDir "nginx-$Version.zip"
    [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
    try {
        Invoke-WebRequest -Uri "https://nginx.org/download/nginx-$Version.zip" -OutFile $zip -UseBasicParsing -ErrorAction Stop
        Expand-Archive -Path $zip -DestinationPath $HomeDir -Force -ErrorAction Stop
        Remove-Item $zip
    }
    catch { Fail "下载失败：$($_.Exception.Message)。可用浏览器打开 https://nginx.org/download/nginx-$Version.zip 下载，解压到 $HomeDir" }
    if (-not (Test-Path $Exe)) { Fail "解压后没有找到 $Exe" }
}

Write-Host "== 准备页面 ==" -ForegroundColor Cyan
if (-not (Test-Path (Join-Path $Pack "js\vue.js"))) { Fail "找不到黑马点评前端：$Pack，用 -Pack 指定 html\hmdp 目录" }
foreach ($file in "nginx.conf", "hmdp\chat.html", "hmdp\shop-detail.html") {
    if (-not (Test-Path (Join-Path $Root "frontend\$file"))) { Fail "缺少 frontend\$file，这是本项目改过的文件，需要先补回来" }
}
New-Item -ItemType Directory -Force -Path $Site | Out-Null
Copy-Item (Join-Path $Pack "*") $Site -Recurse -Force
Copy-Item (Join-Path $Root "frontend\hmdp\*") $Site -Recurse -Force
Copy-Item (Join-Path $Root "frontend\nginx.conf") (Join-Path $NginxDir "conf\nginx.conf") -Force

Get-OurNginx | Stop-Process -Force
Start-Sleep -Seconds 1
if (Get-NetTCPConnection -State Listen -LocalPort 8080 -ErrorAction SilentlyContinue) { Fail "端口 8080 被其他程序占用" }
Push-Location $NginxDir
$check = & $Exe -t 2>&1 | Out-String
$checkExit = $LASTEXITCODE
Pop-Location
if ($checkExit -ne 0) { Write-Host $check; Fail "Nginx 配置检查没通过" }
Start-Process $Exe -WorkingDirectory $NginxDir -WindowStyle Hidden
Start-Sleep -Seconds 2

try { $page = (Invoke-WebRequest "http://127.0.0.1:8080/login.html" -UseBasicParsing -TimeoutSec 5).StatusCode } catch { $page = 0 }
if ($page -ne 200) { Fail "页面打不开，查看 $NginxDir\logs\error.log" }
try { $api = (Invoke-RestMethod "http://127.0.0.1:8080/api/shop/1" -TimeoutSec 5).success } catch { $api = $false }

Write-Host ""
Write-Host "===== 前端已启动 =====" -ForegroundColor Green
if (-not $api) { Write-Host "  [注意] Java 没有响应，先运行 start-local.ps1" -ForegroundColor Yellow }
Write-Host "  登录： http://localhost:8080/login.html"
Write-Host "  首页： http://localhost:8080/"
Write-Host "  助手： http://localhost:8080/chat.html"
