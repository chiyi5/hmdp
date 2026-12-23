<#
  基础设施验收：M0-03 / M0-04
  - 端口与容器状态
  - RocketMQ：NameServer 可达、Broker 注册成功
  - Qdrant：/collections 200
  用法：powershell -ExecutionPolicy Bypass -File .\scripts\verify-infra.ps1
#>
$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $PSScriptRoot
Set-Location $Root

$fail = 0

function Check([string]$Name, [scriptblock]$Action) {
    try {
        & $Action
        Write-Host "[PASS] $Name" -ForegroundColor Green
    } catch {
        Write-Host "[FAIL] $Name -> $($_.Exception.Message)" -ForegroundColor Red
        $script:fail++
    }
}

Check "Docker 可用" {
    $old = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        docker info 2>&1 | Out-Null
        if ($LASTEXITCODE -ne 0) { throw "docker info 返回 $LASTEXITCODE" }
    }
    finally {
        $ErrorActionPreference = $old
    }
}

Check "容器全部运行" {
    $running = @(docker compose -f docker-compose.infra.yml ps --services --filter "status=running" 2>$null)
    if ($LASTEXITCODE -ne 0) { throw "docker compose ps 失败" }
    if ($running.Count -lt 3) { throw "期望 3 个运行中的容器，实际 $($running.Count)：$($running -join ', ')" }
}

Check "RocketMQ Broker 已注册" {
    # broker 容器内 127.0.0.1 不是 namesrv，必须用 compose 服务名
    $old = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        $out = docker exec hmdp-rocketmq-broker sh mqadmin clusterList -n rocketmq-namesrv:9876 2>&1 | Out-String
        $code = $LASTEXITCODE
    }
    finally {
        $ErrorActionPreference = $old
    }
    if ($code -ne 0 -or $out -notmatch "DefaultCluster") {
        throw "clusterList 未看到 DefaultCluster：$out"
    }
}

Check "Qdrant /collections 返回 200" {
    $resp = Invoke-WebRequest -Uri "http://127.0.0.1:6333/collections" -UseBasicParsing -TimeoutSec 5
    if ($resp.StatusCode -ne 200) { throw "HTTP $($resp.StatusCode)" }
    $resp.Content | ConvertFrom-Json | Out-Null
}

if ($fail -gt 0) {
    Write-Host ""
    Write-Host "$fail 项检查失败，查看日志：docker compose -f docker-compose.infra.yml logs --tail=80" -ForegroundColor Red
    exit 1
}
Write-Host ""
Write-Host "===== 基础设施检查全部通过 =====" -ForegroundColor Green
