<#
  M0 Gate 自检脚本
  覆盖：基础设施、Java/Python 健康检查、traceId 端到端、仓库密钥扫描、端口占用
  用法：powershell -ExecutionPolicy Bypass -File .\scripts\verify-m0.ps1
  退出码：0 全部通过；1 有失败项
#>
$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $PSScriptRoot
Set-Location $Root

$script:fail = 0
function Check([string]$Name, [scriptblock]$Action) {
    try {
        & $Action
        Write-Host "[PASS] $Name" -ForegroundColor Green
    } catch {
        Write-Host "[FAIL] $Name -> $($_.Exception.Message)" -ForegroundColor Red
        $script:fail++
    }
}

Write-Host "== M0 验收 ==" -ForegroundColor Cyan

Check "基础设施（RocketMQ / Qdrant）" {
    & powershell -NoProfile -ExecutionPolicy Bypass -File (Join-Path $Root "scripts\verify-infra.ps1")
    if ($LASTEXITCODE -ne 0) { throw "verify-infra.ps1 未通过" }
}

Check "Java /actuator/health = UP" {
    $h = Invoke-RestMethod -Uri "http://127.0.0.1:8081/actuator/health" -TimeoutSec 5
    if ($h.status -ne "UP") { throw "status=$($h.status)" }
}

Check "Python /health = ok" {
    $h = Invoke-RestMethod -Uri "http://127.0.0.1:8090/health" -TimeoutSec 5
    if ($h.status -ne "ok") { throw "status=$($h.status)" }
}

Check "traceId 经 Nginx → Java 后可在日志中查到" {
    $tid = "verify-m0-java-" + (Get-Date -Format "HHmmssfff")
    $r = Invoke-WebRequest -Uri "http://127.0.0.1:8080/api/actuator/health" `
        -Headers @{ "X-Trace-Id" = $tid } -UseBasicParsing -TimeoutSec 5
    $returned = [string]$r.Headers["X-Trace-Id"]
    if ($returned -ne $tid) { throw "响应头回写不一致：$returned" }
    Start-Sleep -Milliseconds 500
    $log = Join-Path $Root "target\logs\hmdp.log"
    if (-not (Test-Path $log)) { throw "日志不存在：$log" }
    if (-not (Select-String -Path $log -Pattern $tid -Quiet)) { throw "日志中未找到 $tid" }
}

Check "traceId 在 Python 日志中可查" {
    $tid = "verify-m0-agent-" + (Get-Date -Format "HHmmssfff")
    $r = Invoke-WebRequest -Uri "http://127.0.0.1:8090/health" `
        -Headers @{ "X-Trace-Id" = $tid } -UseBasicParsing -TimeoutSec 5
    $returned = [string]$r.Headers["X-Trace-Id"]
    if ($returned -ne $tid) { throw "响应头回写不一致：$returned" }
    Start-Sleep -Milliseconds 500
    $log = Join-Path $Root "target\logs\agent.log"
    $err = Join-Path $Root "target\logs\agent-err.log"
    $found = (Test-Path $log) -and (Select-String -Path $log -Pattern $tid -Quiet)
    if (-not $found -and (Test-Path $err)) { $found = Select-String -Path $err -Pattern $tid -Quiet }
    if (-not $found) { throw "Agent 日志中未找到 $tid" }
}

Check "仓库无明文密码 / 私钥 / API Key" {
    # 拆开写，避免脚本自身被扫描命中
    $patterns = @(("root" + "123"), ("BEGIN RSA " + "PRIVATE KEY"), ("BEGIN " + "PRIVATE KEY"), "sk-[A-Za-z0-9]{20,}")
    $hits = @()
    $files = Get-ChildItem -Path $Root -Recurse -File |
        Where-Object { $_.FullName -notmatch "\\target\\|\\.venv\\|\\.git\\|\\.idea\\" }
    foreach ($p in $patterns) {
        $match = $files | Select-String -Pattern $p -ErrorAction SilentlyContinue
        if ($match) { $hits += ($match | ForEach-Object { "$($_.Path):$($_.LineNumber)" }) }
    }
    $pem = $files | Where-Object { $_.Extension -in @(".pem", ".key") }
    if ($pem) { $hits += ($pem | ForEach-Object { $_.FullName }) }
    if ($hits.Count -gt 0) { throw ("发现敏感内容：" + (($hits | Select-Object -Unique) -join "; ")) }
}

Check "端口占用符合约定" {
    $expect = @(8080, 8081, 8090, 9876, 10911, 6333)
    $missing = @()
    foreach ($p in $expect) {
        $row = netstat -ano | Select-String ":$p\s" | Select-String "LISTENING" | Select-Object -First 1
        if (-not $row) { $missing += $p }
    }
    if ($missing.Count -gt 0) { throw "未监听：$($missing -join ', ')" }
}

Write-Host ""
if ($script:fail -gt 0) {
    Write-Host "M0 验收：$($script:fail) 项失败" -ForegroundColor Red
    exit 1
}
Write-Host "===== M0 验收全部通过（G0 可签字）=====" -ForegroundColor Green
