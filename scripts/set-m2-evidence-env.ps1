<#
  写入 G2 取证所需的本地环境变量（只改 %USERPROFILE%\.hmdp\hmdp.env，不入库）。
  - ADMIN_TOKEN：未指定时自动生成随机串
  - SECKILL_TIMEOUT_DELAY_LEVEL=3（10 秒）
  - SECKILL_PAY_TIMEOUT_MINUTES=1
  - SECKILL_RATE_LIMIT / CAPACITY = 100000（压测用）

  用法：
    powershell -ExecutionPolicy Bypass -File .\scripts\set-m2-evidence-env.ps1
    powershell -ExecutionPolicy Bypass -File .\scripts\set-m2-evidence-env.ps1 -AdminToken "固定值"
#>
param(
    [string]$AdminToken = ""
)

$ErrorActionPreference = "Stop"
$path = Join-Path $env:USERPROFILE ".hmdp\hmdp.env"
if (-not (Test-Path $path)) {
    throw "缺少 $path，请先执行 scripts\init-env.ps1"
}

if (-not $AdminToken) {
    $AdminToken = [guid]::NewGuid().ToString("N")
}

$values = [ordered]@{
    ADMIN_TOKEN                  = $AdminToken
    SECKILL_TIMEOUT_DELAY_LEVEL  = "3"
    SECKILL_PAY_TIMEOUT_MINUTES  = "1"
    SECKILL_RATE_LIMIT           = "100000"
    SECKILL_RATE_CAPACITY        = "100000"
}

$lines = @(Get-Content -Path $path)
$seen = @{}
foreach ($key in $values.Keys) {
    $found = $false
    for ($i = 0; $i -lt $lines.Count; $i++) {
        if ($lines[$i] -match "^\s*$key=") {
            $lines[$i] = "$key=$($values[$key])"
            $found = $true
            $seen[$key] = $true
            break
        }
    }
    if (-not $found) {
        $lines += "$key=$($values[$key])"
        $seen[$key] = $true
    }
}

[IO.File]::WriteAllText($path, (($lines -join "`r`n") + "`r`n"),
    (New-Object System.Text.UTF8Encoding($false)))

Write-Host "已写入 $path" -ForegroundColor Green
Write-Host "  ADMIN_TOKEN = $AdminToken"
Write-Host "  SECKILL_TIMEOUT_DELAY_LEVEL = 3 / PAY_TIMEOUT_MINUTES = 1"
Write-Host "  SECKILL_RATE_LIMIT / CAPACITY = 100000"
Write-Host ""
Write-Host "注意：这是取证配置，验完请把限流调回 2、延迟级别调回 9、并清空 ADMIN_TOKEN。" -ForegroundColor Yellow
