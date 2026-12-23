<#
  M7-02 一键集成测试套件：
  覆盖四个组件域，任何失败可精确定位到具体组件：
  1. [MQ-Consumer/MySQL/Redis] MqReliabilityIT（真机 MySQL hmdp_it + Redis DB 15：消费幂等、事务回滚、死信、延迟）
  2. [Contract Java<->Python]  共享 JSON Schema 契约测试（内部 API / MQ 信封 / SSE 事件）
  3. [RAG Index/Retrieve]      切分、索引、混合检索、重排与降级集成测试
  4. [Confirm/Resume/Security] interrupt/resume 确认恢复、越权拒绝与配额保护

  用法：
    powershell -ExecutionPolicy Bypass -File .\scripts\run-m7-it.ps1
#>
param(
    [string]$OutputDir = "docs\evidence"
)

$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $PSScriptRoot
Set-Location $Root
New-Item -ItemType Directory -Force -Path $OutputDir | Out-Null
$stamp = Get-Date -Format "yyyyMMdd-HHmmss"
$logPath = Join-Path $OutputDir "m7-it-$stamp.log"
Start-Transcript -Path $logPath -Force | Out-Null

$script:pass = 0
$script:fail = 0

function Resolve-Maven {
    $cmd = Get-Command mvn -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    $toolsMvn = Get-ChildItem (Join-Path $env:USERPROFILE ".hmdp\tools") -Recurse -Filter mvn.cmd -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($toolsMvn) { return $toolsMvn.FullName }
    $ideaMvn = Get-ChildItem "C:\Program Files\JetBrains" -Directory -ErrorAction SilentlyContinue |
        ForEach-Object { Join-Path $_.FullName "plugins\maven\lib\maven3\bin\mvn.cmd" } |
        Where-Object { Test-Path $_ } | Select-Object -First 1
    if ($ideaMvn) { return $ideaMvn }
    return $null
}

$mvn = Resolve-Maven
if (-not $mvn) { throw "未找到 Maven" }
$py = Join-Path $Root "agent\.venv\Scripts\python.exe"
if (-not (Test-Path $py)) { throw "未找到 Python venv：$py" }

function Run-Stage([string]$Component, [scriptblock]$Action) {
    Write-Host ""
    Write-Host "==== [STAGE] $Component ====" -ForegroundColor Cyan
    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    try {
        & $Action
        $sw.Stop()
        Write-Host ("[PASS] {0} ({1:N1}s)" -f $Component, $sw.Elapsed.TotalSeconds) -ForegroundColor Green
        $script:pass++
    } catch {
        $sw.Stop()
        Write-Host ("[FAIL] {0} ({1:N1}s): {2}" -f $Component, $sw.Elapsed.TotalSeconds, $_.Exception.Message) -ForegroundColor Red
        $script:fail++
    }
}

# 1. MQ 消费/幂等/回滚/死信真机集成测试（MySQL + Redis）
Run-Stage "Component=MQ-Consumer+MySQL+Redis (MqReliabilityIT)" {
    & powershell -NoProfile -ExecutionPolicy Bypass -File (Join-Path $PSScriptRoot "run-m1-it.ps1")
    if ($LASTEXITCODE -ne 0) { throw "MqReliabilityIT 失败 (exit=$LASTEXITCODE)" }
}

# 2. Java <-> Python 契约集成校验
Run-Stage "Component=Contract-Java+Python (M7-03)" {
    $old = $ErrorActionPreference; $ErrorActionPreference = "Continue"
    & $mvn -B -o test "-Dtest=M7ContractSchemaTest"
    $code1 = $LASTEXITCODE
    Push-Location (Join-Path $Root "agent")
    & $py -m pytest tests/test_contracts.py -q
    $code2 = $LASTEXITCODE
    Pop-Location
    $ErrorActionPreference = $old
    if ($code1 -ne 0) { throw "Java 契约测试失败 (exit=$code1)" }
    if ($code2 -ne 0) { throw "Python 契约测试失败 (exit=$code2)" }
}

# 3. RAG 索引与混合检索集成测试
Run-Stage "Component=RAG-Index+Retrieve (Qdrant/BM25/Fallback)" {
    $old = $ErrorActionPreference; $ErrorActionPreference = "Continue"
    Push-Location (Join-Path $Root "agent")
    & $py -m pytest tests/test_rag_ingest.py tests/test_rag_retriever.py tests/test_rag_qdrant.py tests/test_rag_api.py -q
    $code = $LASTEXITCODE
    Pop-Location
    $ErrorActionPreference = $old
    if ($code -ne 0) { throw "RAG 集成测试失败 (exit=$code)" }
}

# 4. Agent 确认恢复与安全越权集成测试
Run-Stage "Component=Agent-ConfirmResume+Security (Java+Python)" {
    $old = $ErrorActionPreference; $ErrorActionPreference = "Continue"
    & $mvn -B -o test "-Dtest=PendingActionServiceTest,M7SecurityMatrixTest,SeckillCoreBoundaryTest"
    $code1 = $LASTEXITCODE
    Push-Location (Join-Path $Root "agent")
    & $py -m pytest tests/test_m6_write_and_memory.py tests/test_api_chat.py tests/test_m7_security_and_hardening.py -q
    $code2 = $LASTEXITCODE
    Pop-Location
    $ErrorActionPreference = $old
    if ($code1 -ne 0) { throw "Java 确认与安全集成测试失败 (exit=$code1)" }
    if ($code2 -ne 0) { throw "Python 确认与安全集成测试失败 (exit=$code2)" }
}

Write-Host ""
Write-Host ("===== M7-02 集成测试汇总：PASS={0} / FAIL={1} =====" -f $script:pass, $script:fail) -ForegroundColor Cyan
Write-Host "日志：$logPath"
Stop-Transcript | Out-Null
if ($script:fail -gt 0) { exit 1 }
exit 0
