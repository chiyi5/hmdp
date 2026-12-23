<#
  M3 信任边界与内部工具 API 验证（G3 证据脚本）

  覆盖：
  1. 未带/伪造/过期/错误受众的委托令牌 → 401
  2. 只读令牌调用写接口 → 403 TOOL_UNAUTHORIZED
  3. 跨用户查询别人的秒杀结果 → 403
  4. 五个读接口返回结构 + 结果裁剪
  5. 领券/秒杀幂等：同一 Idempotency-Key 返回同一结果；换 key 重复领取被业务码拒绝
  6. 审计表按 traceId 可查（需要 ADMIN_TOKEN）

  前置：
  - 服务已启动（start-hmdp.ps1 -Rebuild；首次会生成委托令牌密钥）
  - 本机 redis-cli 可用（读取登录验证码）
  - 已执行 mvn compile（target\classes 与 target\run-classpath.txt 存在）

  用法：
    powershell -ExecutionPolicy Bypass -File .\scripts\verify-m3.ps1
    powershell -ExecutionPolicy Bypass -File .\scripts\verify-m3.ps1 -AdminToken "<ADMIN_TOKEN>"
#>
param(
    [string]$ApiBaseUrl = "http://127.0.0.1:8080",
    [string]$InternalBaseUrl = "http://127.0.0.1:8081",
    [long]$ShopId = 1,
    [string]$PhoneA = "13800138101",
    [string]$PhoneB = "13800138102",
    [string]$AdminToken = $env:ADMIN_TOKEN,
    [string]$KeyDir = (Join-Path $env:USERPROFILE ".hmdp\keys")
)

$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $PSScriptRoot
Set-Location $Root
$script:pass = 0
$script:fail = 0
$script:skip = 0

function Pass([string]$Message) { Write-Host "[PASS] $Message" -ForegroundColor Green; $script:pass++ }
function Fail([string]$Message) { Write-Host "[FAIL] $Message" -ForegroundColor Red; $script:fail++ }
function Skip([string]$Message) { Write-Host "[SKIP] $Message" -ForegroundColor Yellow; $script:skip++ }

function Resolve-RedisCli {
    $cmd = Get-Command redis-cli -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    foreach ($c in @("C:\Program Files\Redis\redis-cli.exe", "C:\Program Files\Redis\redis-cli")) {
        if (Test-Path $c) { return $c }
    }
    return $null
}
$redisCli = Resolve-RedisCli
if (-not $redisCli) { throw "未找到 redis-cli：验证脚本需要读取登录验证码" }

# 未显式传 -AdminToken 时，从本地 env 文件读取；占位符/非 ASCII 视为未提供
if (-not $AdminToken) {
    $envFile = Join-Path $env:USERPROFILE ".hmdp\hmdp.env"
    if (Test-Path $envFile) {
        foreach ($line in Get-Content $envFile) {
            if ($line -match '^\s*ADMIN_TOKEN\s*=\s*(.*)$') {
                $AdminToken = $matches[1].Trim().Trim('"').Trim("'")
                break
            }
        }
    }
}
if ($AdminToken -and $AdminToken -match '[^\x20-\x7E]') {
    Write-Host "[WARN] AdminToken 含非 ASCII 字符（看起来是占位符），本次跳过审计查询" -ForegroundColor Yellow
    $AdminToken = ""
}

$ClasspathFile = Join-Path $Root "target\run-classpath.txt"
if (-not (Test-Path $ClasspathFile)) { throw "缺少 $ClasspathFile，请先 mvn dependency:build-classpath 或 start-hmdp.ps1 -Rebuild" }
$Deps = (Get-Content $ClasspathFile -Raw).Trim()
$RunCp = "$(Join-Path $Root 'target\classes');$Deps"
$Java = (Get-Command java -ErrorAction Stop).Source

function Decode-UserId([string]$Token) {
    $parts = $Token.Split('.')
    if ($parts.Length -lt 2) { throw "token 格式非法" }
    $payload = $parts[1].Replace('-', '+').Replace('_', '/')
    while ($payload.Length % 4 -ne 0) { $payload += "=" }
    $json = [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($payload)) | ConvertFrom-Json
    return [long]$json.userId
}

function Login-User([string]$Phone) {
    Invoke-RestMethod -Uri "$ApiBaseUrl/api/user/code?phone=$Phone" -Method Post -TimeoutSec 10 | Out-Null
    $code = (& $redisCli -h 127.0.0.1 -p 6379 GET "login:code:$Phone" 2>&1 | Out-String).Trim()
    if (-not $code -or $code -eq "(nil)") { throw "取验证码失败 phone=$Phone" }
    $body = @{ phone = $Phone; code = $code } | ConvertTo-Json
    $login = Invoke-RestMethod -Uri "$ApiBaseUrl/api/user/login" -Method Post `
        -ContentType "application/json" -Body $body -TimeoutSec 10
    if (-not $login.success) { throw "登录失败 phone=$Phone：$($login.errorMsg)" }
    return $login.data.accessToken
}

function New-Delegation([long]$UserId, [string]$SessionId, [string]$Scopes, [int]$Ttl = 300) {
    $token = & $Java -cp $RunCp com.hmdp.tools.DelegationTokenCli $KeyDir $UserId $SessionId $Scopes $Ttl 2>&1
    if ($LASTEXITCODE -ne 0) { throw "签发委托令牌失败：$token" }
    return ($token | Out-String).Trim()
}

function Invoke-Internal([string]$Method, [string]$Path, [string]$Token, [hashtable]$Headers = @{}, $Body = $null) {
    $allHeaders = @{}
    foreach ($k in $Headers.Keys) { $allHeaders[$k] = $Headers[$k] }
    if ($Token) { $allHeaders["Authorization"] = "Bearer $Token" }

    $request = [System.Net.HttpWebRequest]::Create("$InternalBaseUrl$Path")
    $request.Method = $Method
    $request.Timeout = 20000
    $request.ReadWriteTimeout = 20000
    foreach ($k in $allHeaders.Keys) { $request.Headers[$k] = $allHeaders[$k] }
    if ($null -ne $Body) {
        $jsonBody = $Body | ConvertTo-Json -Depth 6
        $bytes = [Text.Encoding]::UTF8.GetBytes($jsonBody)
        $request.ContentType = "application/json"
        $request.ContentLength = $bytes.Length
        $stream = $request.GetRequestStream()
        $stream.Write($bytes, 0, $bytes.Length)
        $stream.Close()
    }

    $response = $null
    try {
        $response = $request.GetResponse()
    }
    catch [System.Net.WebException] {
        $response = $_.Exception.Response
        if (-not $response) { throw }
    }

    try {
        $status = [int]$response.StatusCode
        $headerMap = @{}
        foreach ($k in $response.Headers.AllKeys) { $headerMap[$k] = $response.Headers[$k] }
        $reader = New-Object System.IO.StreamReader($response.GetResponseStream(), [Text.Encoding]::UTF8)
        $text = $reader.ReadToEnd()
        $reader.Dispose()
        $json = $null
        try { $json = $text | ConvertFrom-Json } catch { }
        return [pscustomobject]@{
            Status  = $status
            Code    = if ($json) { $json.code } else { $null }
            Body    = $json
            Raw     = $text
            Headers = $headerMap
        }
    }
    finally {
        $response.Close()
    }
}

function Assert-Equal($Actual, $Expected, [string]$Name) {
    if ($Actual -eq $Expected) { Pass "$Name（$Actual）" }
    else { Fail "$Name：期望 $Expected，实际 $Actual" }
}

Write-Host "== M3 内部工具 API 验证 api=$ApiBaseUrl internal=$InternalBaseUrl ==" -ForegroundColor Cyan

# 0) 登录两个用户，拿 userId 与 access token（access token 只用于确认身份，不传给 Python）
$tokenA = Login-User $PhoneA
$tokenB = Login-User $PhoneB
$userA = Decode-UserId $tokenA
$userB = Decode-UserId $tokenB
Pass "登录用户 A userId=$userA / B userId=$userB"

# 1) 构造验证数据：普通券 + 秒杀券（/voucher/** 不要求登录）
$stamp = Get-Date -Format "HHmmss"
$ordinary = Invoke-RestMethod -Uri "$ApiBaseUrl/api/voucher" -Method Post -ContentType "application/json" `
    -Body (@{ shopId = $ShopId; title = "M3 普通券 $stamp"; subTitle = "验证用"; rules = "本地验证";
               payValue = 1; actualValue = 10; type = 0; status = 1 } | ConvertTo-Json) -TimeoutSec 10
if (-not $ordinary.success) { throw "创建普通券失败：$($ordinary.errorMsg)" }
$ordinaryId = [long]$ordinary.data

$begin = (Get-Date).AddMinutes(-1).ToString("yyyy-MM-dd HH:mm:ss")
$end = (Get-Date).AddDays(1).ToString("yyyy-MM-dd HH:mm:ss")
$seckill = Invoke-RestMethod -Uri "$ApiBaseUrl/api/voucher/seckill" -Method Post -ContentType "application/json" `
    -Body (@{ shopId = $ShopId; title = "M3 秒杀券 $stamp"; subTitle = "验证用"; rules = "本地验证";
               payValue = 1; actualValue = 10; type = 1; stock = 2; beginTime = $begin; endTime = $end } | ConvertTo-Json) -TimeoutSec 10
if (-not $seckill.success) { throw "创建秒杀券失败：$($seckill.errorMsg)" }
$seckillId = [long]$seckill.data
Pass "测试券就绪 ordinary=$ordinaryId seckill=$seckillId"

# 2) 签发不同权限的委托令牌
$readToken = New-Delegation $userA "m3-session-a" "tools:read" 300
$writeToken = New-Delegation $userA "m3-session-a" "tools:read,tools:write" 300
$readTokenB = New-Delegation $userB "m3-session-b" "tools:read" 300
$expiredToken = New-Delegation $userA "m3-session-a" "tools:read" -1

$oldAudience = $env:AGENT_DELEGATION_AUDIENCE
$env:AGENT_DELEGATION_AUDIENCE = "wrong-audience"
try { $wrongAudToken = New-Delegation $userA "m3-session-a" "tools:read" 300 }
finally { $env:AGENT_DELEGATION_AUDIENCE = $oldAudience }
Pass "委托令牌签发完成（read/write/other-user/expired/wrong-aud）"

# 3) 鉴权矩阵
$r = Invoke-Internal GET "/internal/agent/profile"
Assert-Equal $r.Status 401 "无令牌访问被拒绝"
Assert-Equal $r.Code "UNAUTHORIZED" "无令牌错误码"

$r = Invoke-Internal GET "/internal/agent/profile" "not-a-jwt"
Assert-Equal $r.Status 401 "伪造令牌被拒绝"

$r = Invoke-Internal GET "/internal/agent/profile" $expiredToken
Assert-Equal $r.Status 401 "过期令牌被拒绝"
if ($r.Headers["X-Internal-Deny"] -eq "EXPIRED") { Pass "过期原因标记为 EXPIRED" }
else { Fail "过期原因标记：$($r.Headers['X-Internal-Deny'])" }

$r = Invoke-Internal GET "/internal/agent/profile" $wrongAudToken
Assert-Equal $r.Status 401 "错误受众令牌被拒绝"

$r = Invoke-Internal POST "/internal/agent/vouchers/$ordinaryId/claim" $readToken @{ "Idempotency-Key" = "m3-readonly-01" }
Assert-Equal $r.Status 403 "只读令牌调用写接口被拒绝"
Assert-Equal $r.Code "TOOL_UNAUTHORIZED" "只读越权错误码"

# 4) 读接口
$r = Invoke-Internal GET "/internal/agent/shops/search?typeId=1&page=1" $readToken
Assert-Equal $r.Status 200 "shops/search 返回 200"
if ($r.Body.data.items.Count -le 5) { Pass "shops/search 结果裁剪 ≤5（实际 $($r.Body.data.items.Count)）" }
else { Fail "shops/search 未裁剪：$($r.Body.data.items.Count)" }
if ($null -ne $r.Body.data.total) { Pass "shops/search 带 total=$($r.Body.data.total)" } else { Fail "shops/search 缺 total" }

$r = Invoke-Internal GET "/internal/agent/shops/1" $readToken
Assert-Equal $r.Status 200 "shops/1 返回 200"

$r = Invoke-Internal GET "/internal/agent/vouchers?shopId=$ShopId&limit=5" $readToken
Assert-Equal $r.Status 200 "vouchers 列表返回 200"

$r = Invoke-Internal GET "/internal/agent/profile?limit=8" $readToken
Assert-Equal $r.Status 200 "profile 返回 200"
if ($r.Body.data.userId -eq $userA) { Pass "profile userId 来自令牌 sub" }
else { Fail "profile userId=$($r.Body.data.userId)，期望 $userA" }

# 5) 领券幂等
$claimKey = "m3-claim-" + [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
$r1 = Invoke-Internal POST "/internal/agent/vouchers/$ordinaryId/claim" $writeToken @{ "Idempotency-Key" = $claimKey }
$r2 = Invoke-Internal POST "/internal/agent/vouchers/$ordinaryId/claim" $writeToken @{ "Idempotency-Key" = $claimKey }
Assert-Equal $r1.Status 200 "首次领券成功"
Assert-Equal $r1.Body.data.status "CLAIMED" "首次领券状态"
Assert-Equal $r2.Status 200 "同一幂等键重放 200"
if ($r2.Body.data.voucherId -eq $ordinaryId) { Pass "同一幂等键返回同一结果" } else { Fail "幂等重放结果不一致" }

$r3 = Invoke-Internal POST "/internal/agent/vouchers/$ordinaryId/claim" $writeToken @{ "Idempotency-Key" = ($claimKey + "-new") }
Assert-Equal $r3.Code "VOUCHER_ALREADY_CLAIMED" "换幂等键重复领取被业务码拒绝"

# 6) 秒杀幂等 + 结果查询 + 跨用户
$seckillKey = "m3-seckill-" + [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
$s1 = Invoke-Internal POST "/internal/agent/seckill/$seckillId" $writeToken @{ "Idempotency-Key" = $seckillKey } @{ voucherId = $seckillId }
$s2 = Invoke-Internal POST "/internal/agent/seckill/$seckillId" $writeToken @{ "Idempotency-Key" = $seckillKey } @{ voucherId = $seckillId }
Assert-Equal $s1.Status 202 "首次秒杀返回 202"
Assert-Equal $s2.Status 202 "同一幂等键重放 202"
if ($s1.Body.data.requestId -and $s1.Body.data.requestId -eq $s2.Body.data.requestId) {
    Pass "同一幂等键返回同一 requestId=$($s1.Body.data.requestId)"
} else {
    Fail "秒杀幂等 requestId 不一致：$($s1.Body.data.requestId) / $($s2.Body.data.requestId)"
}
$requestId = $s1.Body.data.requestId

$seenStatus = $null
for ($i = 0; $i -lt 20; $i++) {
    $res = Invoke-Internal GET "/internal/agent/orders/result/$requestId" $readToken
    if ($res.Status -ne 200) { Fail "结果查询返回 $($res.Status)：$($res.Code)"; break }
    $seenStatus = $res.Body.data.status
    if ($seenStatus -in @("CREATED", "PAID", "FAILED", "CANCELLED")) { break }
    Start-Sleep -Milliseconds 500
}
if ($seenStatus) { Pass "结果查询可读，最终状态=$seenStatus" } else { Fail "结果查询未拿到状态" }

$cross = Invoke-Internal GET "/internal/agent/orders/result/$requestId" $readTokenB
Assert-Equal $cross.Status 403 "跨用户查询他人结果被拒绝"
Assert-Equal $cross.Code "FORBIDDEN" "跨用户错误码"

# 7) 审计：带固定 traceId 调一次，再按 traceId 查
$traceId = "m3-verify-" + (Get-Date -Format "yyyyMMddHHmmss")
$r = Invoke-Internal GET "/internal/agent/shops/1" $readToken @{ "X-Trace-Id" = $traceId }
Assert-Equal $r.Status 200 "带 traceId 的读调用成功"
if ($AdminToken) {
    try {
        $auditResp = Invoke-RestMethod -Uri "$InternalBaseUrl/admin/agent-audit?traceId=$traceId" -Headers @{ "X-Admin-Token" = $AdminToken } -TimeoutSec 10
        $audit = @($auditResp.data)
        if ($audit.Count -ge 1 -and $audit[0].tool -eq "get_shop_detail") {
            Pass "审计可按 traceId 串联（tool=$($audit[0].tool) user=$($audit[0].userId)）"
        } else {
            Fail "审计记录缺失或工具名不符（$($audit.Count) 条）"
        }
    } catch { Fail "查询审计失败：$($_.Exception.Message)" }
} else {
    Skip "未提供 AdminToken，跳过审计查询（设置 -AdminToken 或 `$env:ADMIN_TOKEN）"
}

Write-Host ""
Write-Host "== 结果：PASS=$script:pass FAIL=$script:fail SKIP=$script:skip ==" -ForegroundColor Cyan
if ($script:fail -gt 0) { exit 1 }
exit 0
