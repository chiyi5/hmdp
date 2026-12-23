<#
  把 M2 取证配置恢复为日常默认值（不再 10 秒超时、不再放宽限流、关闭管理接口）。
  用法：
    powershell -ExecutionPolicy Bypass -File .\scripts\reset-m2-env.ps1
  之后需要重启服务生效。
#>
param()

$ErrorActionPreference = "Stop"
$path = Join-Path $env:USERPROFILE ".hmdp\hmdp.env"
if (-not (Test-Path $path)) { throw "缺少 $path" }

$values = [ordered]@{
    ADMIN_TOKEN                 = ""
    SECKILL_TIMEOUT_DELAY_LEVEL = "9"
    SECKILL_PAY_TIMEOUT_MINUTES = "5"
    SECKILL_RATE_LIMIT          = "2"
    SECKILL_RATE_CAPACITY       = "2"
}

$lines = @(Get-Content -Path $path)
foreach ($key in $values.Keys) {
    $found = $false
    for ($i = 0; $i -lt $lines.Count; $i++) {
        if ($lines[$i] -match "^\s*$key=") {
            $lines[$i] = "$key=$($values[$key])"
            $found = $true
            break
        }
    }
    if (-not $found) { $lines += "$key=$($values[$key])" }
}
[IO.File]::WriteAllText($path, (($lines -join "`r`n") + "`r`n"),
    (New-Object System.Text.UTF8Encoding($false)))

Write-Host "已恢复默认配置：5 分钟超时、每 IP 2/s、ADMIN_TOKEN 关闭" -ForegroundColor Green
Write-Host "请重启：powershell -ExecutionPolicy Bypass -File .\start-hmdp.ps1"
