<#
  启动本地基础设施：RocketMQ（NameServer + Broker）与 Qdrant
  前置：Docker Desktop 已启动
  用法：
    powershell -ExecutionPolicy Bypass -File .\scripts\start-infra.ps1
    powershell -ExecutionPolicy Bypass -File .\scripts\start-infra.ps1 -Pull   # 先拉镜像
#>
param(
    [switch]$Pull
)

$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $PSScriptRoot
Set-Location $Root

function Test-Port([int]$Port) {
    $client = New-Object System.Net.Sockets.TcpClient
    try {
        $iar = $client.BeginConnect("127.0.0.1", $Port, $null, $null)
        return $iar.AsyncWaitHandle.WaitOne(500) -and $client.Connected
    } catch {
        return $false
    } finally {
        $client.Close()
    }
}

function Test-DockerRunning {
    $old = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        docker info 2>&1 | Out-Null
        return ($LASTEXITCODE -eq 0)
    }
    finally {
        $ErrorActionPreference = $old
    }
}

if (-not (Get-Command docker -ErrorAction SilentlyContinue)) {
    throw "未找到 docker 命令：请安装并启动 Docker Desktop"
}
if (-not (Test-DockerRunning)) {
    throw "Docker 未运行：请先启动 Docker Desktop，等待鲸鱼图标变绿后重试"
}

foreach ($p in @(9876, 10911, 6333)) {
    if (Test-Port $p) { Write-Host "   端口 $p 已被占用（可能是上次启动的容器，继续执行）" -ForegroundColor Yellow }
}

if ($Pull) {
    Write-Host "== 拉取镜像 ==" -ForegroundColor Cyan
    docker compose -f docker-compose.infra.yml pull
}

Write-Host "== 启动 RocketMQ / Qdrant ==" -ForegroundColor Cyan
docker compose -f docker-compose.infra.yml up -d
if ($LASTEXITCODE -ne 0) { throw "docker compose up 失败" }

Write-Host "== 等待健康检查 ==" -ForegroundColor Cyan
$deadline = (Get-Date).AddMinutes(2)
$ready = $false
while ((Get-Date) -lt $deadline) {
    Start-Sleep -Seconds 3

    $brokerStatus = ""
    try {
        $brokerStatus = (docker inspect -f "{{.State.Status}}" hmdp-rocketmq-broker 2>$null | Out-String).Trim()
    } catch { }

    if ($brokerStatus -eq "restarting" -or $brokerStatus -eq "exited" -or $brokerStatus -eq "dead") {
        Write-Host "   RocketMQ Broker 状态：$brokerStatus，最近日志：" -ForegroundColor Red
        docker logs --tail 60 hmdp-rocketmq-broker
        throw "RocketMQ Broker 启动失败，请根据上面日志排查（常见：内存不足、store 目录权限）"
    }

    $qdrantOk = $false
    try {
        $resp = Invoke-WebRequest -Uri "http://127.0.0.1:6333/collections" -UseBasicParsing -TimeoutSec 2
        $qdrantOk = ($resp.StatusCode -eq 200)
    } catch { }

    if ($qdrantOk -and ($brokerStatus -eq "running") -and (Test-Port 9876) -and (Test-Port 10911)) {
        $ready = $true
        break
    }
    Write-Host "   等待中 ...（broker=$brokerStatus）"
}
if (-not $ready) {
    docker compose -f docker-compose.infra.yml ps
    throw "基础设施未在 2 分钟内就绪，请查看：docker compose -f docker-compose.infra.yml logs --tail=50"
}

docker compose -f docker-compose.infra.yml ps
Write-Host ""
Write-Host "===== 基础设施就绪 =====" -ForegroundColor Green
Write-Host "  RocketMQ NameServer : 127.0.0.1:9876"
Write-Host "  RocketMQ Broker     : 127.0.0.1:10911 (HA 10909)"
Write-Host "  Qdrant HTTP         : http://127.0.0.1:6333"
Write-Host "  验证：powershell -ExecutionPolicy Bypass -File .\scripts\verify-infra.ps1"
