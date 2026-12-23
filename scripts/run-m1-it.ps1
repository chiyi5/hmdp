<#
  运行 M1 消息可靠性集成测试，并强制校验用例数。

  背景：JUnit 5 的 @EnabledIfEnvironmentVariable 只读操作系统环境变量，
  用 -DRUN_MQ_IT=true 会导致 0 用例静默跳过、构建仍然是绿色。
  本脚本统一设置环境变量，并解析 Surefire 输出，用例数不足直接失败。

  用法：
    powershell -ExecutionPolicy Bypass -File .\scripts\run-m1-it.ps1
        默认复用本机 MySQL/Redis（hmdp_it 库、Redis DB 15），不需要 Docker；
        数据库账号从 %USERPROFILE%\.hmdp\hmdp.env 读取。

    powershell -ExecutionPolicy Bypass -File .\scripts\run-m1-it.ps1 -UseTestcontainers
        改用 Testcontainers 启动 MySQL/Redis（需要 Docker；Docker 29 + TC 1.19 可能不兼容）。
#>
param(
    [string]$TestClass = "MqReliabilityIT",
    [int]$ExpectedTests = 5,
    [switch]$UseTestcontainers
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

if ($UseTestcontainers) {
    Remove-Item Env:IT_USE_LOCAL_INFRA -ErrorAction SilentlyContinue
    Write-Host "== 测试基础设施：Testcontainers（需要 Docker）==" -ForegroundColor Cyan
} else {
    $envFile = Join-Path $env:USERPROFILE ".hmdp\hmdp.env"
    if (-not (Test-Path $envFile)) {
        throw "缺少 $envFile，请先执行 start-hmdp.ps1 初始化本地环境"
    }
    $dbUser = "root"
    $dbPassword = ""
    foreach ($line in Get-Content $envFile) {
        if ($line -match '^\s*DB_USER=(.*)$') {
            $dbUser = $matches[1].Trim()
        } elseif ($line -match '^\s*DB_PASSWORD=(.*)$') {
            $dbPassword = $matches[1].Trim()
        }
    }
    if (-not (Test-Port 3306)) { throw "本机 MySQL 3306 未监听，请先启动 MySQL80 服务" }
    if (-not (Test-Port 6379)) { throw "本机 Redis 6379 未监听，请先启动 Redis 服务" }

    $env:IT_USE_LOCAL_INFRA = "true"
    $env:IT_DB_URL = "jdbc:mysql://127.0.0.1:3306/hmdp_it?createDatabaseIfNotExist=true&useSSL=false&serverTimezone=UTC&allowPublicKeyRetrieval=true&characterEncoding=utf8"
    $env:IT_DB_USER = $dbUser
    $env:IT_DB_PASSWORD = $dbPassword
    $env:IT_REDIS_HOST = "127.0.0.1"
    $env:IT_REDIS_PORT = "6379"
    $env:IT_REDIS_DB = "15"
    Write-Host "== 测试基础设施：本机 MySQL/Redis（hmdp_it、Redis DB 15）==" -ForegroundColor Cyan
}
Write-Host ""

function Resolve-Maven {
    $cmd = Get-Command mvn -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }

    $toolsMvn = Get-ChildItem (Join-Path $env:USERPROFILE ".hmdp\tools") -Recurse -Filter mvn.cmd -ErrorAction SilentlyContinue |
        Select-Object -First 1
    if ($toolsMvn) { return $toolsMvn.FullName }

    $ideaRoot = "C:\Program Files\JetBrains"
    if (Test-Path $ideaRoot) {
        $ideaMvn = Get-ChildItem $ideaRoot -Recurse -Filter mvn.cmd -ErrorAction SilentlyContinue |
            Select-Object -First 1
        if ($ideaMvn) { return $ideaMvn.FullName }
    }
    return $null
}

$mvn = Resolve-Maven
if (-not $mvn) {
    throw "未找到 Maven：请先执行 start-hmdp.ps1 -Rebuild（会自动下载），或把 mvn 加入 PATH"
}

$log = Join-Path $Root "target\m1-it.log"
New-Item -ItemType Directory -Force -Path (Split-Path $log) | Out-Null

Write-Host "== Maven / Java ==" -ForegroundColor Cyan
$oldEapVersion = $ErrorActionPreference
$ErrorActionPreference = "Continue"
try { & $mvn -v } finally { $ErrorActionPreference = $oldEapVersion }
Write-Host ""

Write-Host "== 运行 $TestClass（RUN_MQ_IT=true）==" -ForegroundColor Cyan
$env:RUN_MQ_IT = "true"
$oldEap = $ErrorActionPreference
$ErrorActionPreference = "Continue"
try {
    # 先捕获再落盘，避免 PS 5.1 的 Tee-Object 默认写成 UTF-16
    $output = & $mvn test "-Dtest=$TestClass" 2>&1
    $mvnExit = $LASTEXITCODE
    $output | Out-File -FilePath $log -Encoding UTF8
    $output | ForEach-Object { Write-Host $_ }
}
finally {
    $ErrorActionPreference = $oldEap
    Remove-Item Env:RUN_MQ_IT -ErrorAction SilentlyContinue
}

$content = Get-Content -Path $log -Raw
$resultMatches = [regex]::Matches($content, "Tests run:\s*(\d+),\s*Failures:\s*(\d+),\s*Errors:\s*(\d+),\s*Skipped:\s*(\d+)")
if ($resultMatches.Count -eq 0) {
    throw "未能从 $log 解析测试结果，Maven 退出码=$mvnExit"
}

$last = $resultMatches[$resultMatches.Count - 1]
$run = [int]$last.Groups[1].Value
$failures = [int]$last.Groups[2].Value
$errors = [int]$last.Groups[3].Value
$skipped = [int]$last.Groups[4].Value

Write-Host ""
Write-Host ("用例：run={0} failures={1} errors={2} skipped={3}" -f $run, $failures, $errors, $skipped)

if ($run -ne $ExpectedTests) {
    throw "只运行了 $run 个用例（预期 $ExpectedTests）。检查 RUN_MQ_IT 是否生效，或测试类是否被跳过。日志：$log"
}
if ($failures -ne 0 -or $errors -ne 0) {
    throw "存在失败用例：failures=$failures errors=$errors，日志：$log"
}
if ($skipped -ne 0) {
    throw "存在跳过用例：skipped=$skipped，日志：$log"
}
if ($mvnExit -ne 0) {
    throw "Maven 退出码为 $mvnExit，日志：$log"
}

Write-Host "===== M1 IT 通过：$run/$ExpectedTests =====" -ForegroundColor Green

# 证据留存：docs/evidence/ 下的日志是 G1-A 签字依据
$evidenceDir = Join-Path $Root "docs\evidence"
New-Item -ItemType Directory -Force -Path $evidenceDir | Out-Null
$evidence = Join-Path $evidenceDir ("m1-it-" + (Get-Date -Format "yyyyMMdd-HHmmss") + ".log")
Copy-Item -Path $log -Destination $evidence -Force
Write-Host "证据已保存：$evidence" -ForegroundColor Green
