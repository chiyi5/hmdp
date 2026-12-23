<#
  M2 端到端验证（G2 证据脚本）
  自动完成：创建测试秒杀券 → 取验证码 → 登录 → 秒杀下单 → 轮询结果 → 三方一致性核对。

  前置：
  - 服务已启动（start-hmdp.ps1）
  - 本机 redis-cli 可用（读取登录验证码）
  - 本机 mysql 可用（最后的一致性核对）

  用法：
    powershell -ExecutionPolicy Bypass -File .\scripts\verify-m2-flow.ps1
    powershell -ExecutionPolicy Bypass -File .\scripts\verify-m2-flow.ps1 -Phone 13900000001 -Stock 100
#>
param(
    [string]$BaseUrl = "http://127.0.0.1:8080",
    [string]$Phone = "13800138000",
    [int]$Stock = 100,
    [long]$VoucherId = 0,
    [int]$PollTimes = 20
)

$ErrorActionPreference = "Stop"
$script:fail = 0

function Fail([string]$Message) {
    Write-Host "[FAIL] $Message" -ForegroundColor Red
    $script:fail++
}
function Pass([string]$Message) {
    Write-Host "[PASS] $Message" -ForegroundColor Green
}

function Resolve-RedisCli {
    $cmd = Get-Command redis-cli -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    $candidates = @("C:\Program Files\Redis\redis-cli.exe", "C:\Program Files\Redis\redis-cli")
    foreach ($c in $candidates) { if (Test-Path $c) { return $c } }
    return $null
}

$redisCli = Resolve-RedisCli
if (-not $redisCli) {
    Write-Host "[WARN] 未找到 redis-cli，将改为从 target\logs\hmdp.log 读取登录验证码" -ForegroundColor Yellow
}

Write-Host "== M2 端到端验证 base=$BaseUrl ==" -ForegroundColor Cyan

# 1) 创建测试秒杀券（/voucher/** 不需要登录）
if ($VoucherId -le 0) {
    $begin = (Get-Date).AddMinutes(-1).ToString("yyyy-MM-dd HH:mm:ss")
    $end = (Get-Date).AddDays(1).ToString("yyyy-MM-dd HH:mm:ss")
    $payload = @{
        shopId      = 1
        title       = "M2 验证券 " + (Get-Date -Format "HHmmss")
        subTitle    = "端到端验证"
        rules       = "仅用于本地验证"
        payValue    = 1
        actualValue = 10
        type        = 1
        stock       = $Stock
        beginTime   = $begin
        endTime     = $end
    } | ConvertTo-Json

    $created = Invoke-RestMethod -Uri "$BaseUrl/api/voucher/seckill" -Method Post `
        -ContentType "application/json" -Body $payload -TimeoutSec 10
    if (-not $created.success) {
        throw "创建秒杀券失败：$($created.errorMsg)"
    }
    $VoucherId = [long]$created.data
    Pass "创建秒杀券 voucherId=$VoucherId stock=$Stock"
} else {
    Write-Host "[INFO] 使用已有秒杀券 voucherId=$VoucherId"
}

# 2) 获取验证码并登录
Invoke-RestMethod -Uri "$BaseUrl/api/user/code?phone=$Phone" -Method Post -TimeoutSec 10 | Out-Null
$code = $null
if ($redisCli) {
    $code = (& $redisCli -h 127.0.0.1 -p 6379 GET "login:code:$Phone" 2>&1 | Out-String).Trim()
    if ($code -eq "(nil)") { $code = $null }
}
if (-not $code) {
    # 兜底：UserServiceImpl 在 DEBUG 日志里打印“验证码：123456”
    $log = Join-Path (Split-Path -Parent $PSScriptRoot) "target\logs\hmdp.log"
    if (Test-Path $log) {
        $match = Select-String -Path $log -Pattern "验证码：(\d{6})" | Select-Object -Last 1
        if ($match) { $code = $match.Matches[0].Groups[1].Value }
    }
}
if (-not $code) {
    throw "无法获取登录验证码：redis-cli 不可用且日志中未找到验证码"
}
$loginBody = @{ phone = $Phone; code = $code } | ConvertTo-Json
$login = Invoke-RestMethod -Uri "$BaseUrl/api/user/login" -Method Post `
    -ContentType "application/json" -Body $loginBody -TimeoutSec 10
if (-not $login.success) {
    throw "登录失败：$($login.errorMsg)"
}
$token = $login.data.accessToken
if (-not $token) {
    throw "登录返回缺少 accessToken"
}
Pass "登录成功 userId=$($login.data.userId)"
$headers = @{ Authorization = "Bearer $token" }

# 3) 发起秒杀
$requestId = $null
$status = $null
try {
    $submit = Invoke-RestMethod -Uri "$BaseUrl/api/voucher-order/seckill/$VoucherId" -Method Post `
        -Headers $headers -TimeoutSec 10
    if ($submit.success -and $submit.data) {
        $requestId = $submit.data.requestId
        $status = $submit.data.status
        Pass "接单成功 requestId=$requestId status=$status"
    } else {
        Fail "接单被拒绝：$($submit.errorMsg)"
    }
} catch {
    $resp = $_.Exception.Response
    $code = if ($resp) { [int]$resp.StatusCode } else { 0 }
    Fail "接单请求异常 HTTP=$code：$($_.Exception.Message)"
}

# 4) 轮询结果
if ($requestId) {
    $final = $null
    for ($i = 0; $i -lt $PollTimes; $i++) {
        Start-Sleep -Milliseconds 500
        try {
            $result = Invoke-RestMethod -Uri "$BaseUrl/api/voucher-order/result/$requestId" `
                -Headers $headers -TimeoutSec 5
            if ($result.success -and $result.data) {
                $final = $result.data
                if (@("CREATED", "PAID", "FAILED", "CANCELLED") -contains $final.status) {
                    break
                }
            }
        } catch {
            if ($_.Exception.Response -and [int]$_.Exception.Response.StatusCode -eq 404) {
                continue
            }
        }
    }

    if (-not $final) {
        Fail "轮询 $PollTimes 次仍未拿到结果"
    } elseif ($final.status -eq "CREATED" -or $final.status -eq "PAID") {
        Pass "落单成功 status=$($final.status) orderId=$($final.orderId)"
    } else {
        Fail "落单失败 status=$($final.status) reason=$($final.reason)"
    }
}

# 5) 三方一致性核对
if ($script:fail -eq 0) {
    Write-Host ""
    & powershell -NoProfile -ExecutionPolicy Bypass -File (Join-Path $PSScriptRoot "verify-seckill.ps1") -VoucherId $VoucherId
    if ($LASTEXITCODE -ne 0) {
        Fail "一致性核对未通过"
    }
}

Write-Host ""
if ($script:fail -gt 0) {
    Write-Host "M2 端到端验证未通过：$($script:fail) 项失败（voucherId=$VoucherId）" -ForegroundColor Red
    exit 1
}
Write-Host "===== M2 端到端验证通过（voucherId=$VoucherId）=====" -ForegroundColor Green
