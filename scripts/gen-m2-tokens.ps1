<#
  批量生成压测用登录 token（每个 token 对应一个独立用户）。
  输出到 target\m2-tokens.txt（不入库），用逗号分隔，直接喂给 k6 的 TOKENS。

  用法：
    powershell -ExecutionPolicy Bypass -File .\scripts\gen-m2-tokens.ps1 -Count 2000
#>
param(
    [int]$Count = 2000,
    [string]$BaseUrl = "http://127.0.0.1:8080",
    [string]$OutFile = "target\m2-tokens.txt"
)

$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $PSScriptRoot
Set-Location $Root

function Resolve-RedisCli {
    $cmd = Get-Command redis-cli -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    foreach ($c in @("C:\Program Files\Redis\redis-cli.exe", "C:\Program Files\Redis\redis-cli")) {
        if (Test-Path $c) { return $c }
    }
    return $null
}

$redisCli = Resolve-RedisCli
if (-not $redisCli) { throw "未找到 redis-cli，无法读取登录验证码" }

New-Item -ItemType Directory -Force -Path (Split-Path $OutFile) | Out-Null
$tokens = New-Object System.Collections.Generic.List[string]

for ($i = 0; $i -lt $Count; $i++) {
    $phone = "139" + (10000000 + $i).ToString()
    Invoke-RestMethod -Uri "$BaseUrl/api/user/code?phone=$phone" -Method Post -TimeoutSec 10 | Out-Null
    $code = (& $redisCli -h 127.0.0.1 -p 6379 GET "login:code:$phone" 2>&1 | Out-String).Trim()
    if (-not $code -or $code -eq "(nil)") {
        throw "取验证码失败 phone=$phone"
    }
    $body = @{ phone = $phone; code = $code } | ConvertTo-Json
    $login = Invoke-RestMethod -Uri "$BaseUrl/api/user/login" -Method Post `
        -ContentType "application/json" -Body $body -TimeoutSec 10
    if (-not $login.success) { throw "登录失败 phone=$phone：$($login.errorMsg)" }
    $tokens.Add($login.data.accessToken)

    if (($i + 1) % 50 -eq 0) {
        Write-Host "   已生成 $($i + 1)/$Count"
    }
}

[IO.File]::WriteAllText((Join-Path $Root $OutFile), ($tokens -join ","),
    (New-Object System.Text.UTF8Encoding($false)))
Write-Host "token 已写入 $OutFile（$Count 个）" -ForegroundColor Green
