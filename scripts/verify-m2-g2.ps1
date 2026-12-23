<#
  M2 / G2 证据脚本
  覆盖：重复点击、延迟取消（含已支付不误取消）、消费者暂停/恢复与重复投递、对账差异注入与安全修复。
  2000 并发压测需要 k6 与多用户 token，本脚本只给出命令，不代替压测。

  前置：
  - 服务已启动，且设置了 ADMIN_TOKEN（故障注入与对账需要）
  - 本机 mysql / redis-cli 可用
  - 超时验证需要把 SECKILL_TIMEOUT_DELAY_LEVEL 设为 3（10 秒）并重启

  用法：
    powershell -ExecutionPolicy Bypass -File .\scripts\verify-m2-g2.ps1 -Group all
    powershell -ExecutionPolicy Bypass -File .\scripts\verify-m2-g2.ps1 -Group repeat
#>
param(
    [ValidateSet("all", "repeat", "timeout", "fault", "reconcile")]
    [string]$Group = "all",
    [string]$BaseUrl = "http://127.0.0.1:8080",
    [string]$Phone = "13800138000",
    [string]$AdminToken = "",
    [int]$WaitSeconds = 40,
    [switch]$SkipBrokerPause
)

$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $PSScriptRoot
$script:fail = 0
$script:evidenceDir = Join-Path $Root "docs\evidence"
New-Item -ItemType Directory -Force -Path $script:evidenceDir | Out-Null
$transcript = Join-Path $script:evidenceDir ("m2-" + $Group + "-" + (Get-Date -Format "yyyyMMdd-HHmmss") + ".log")
Start-Transcript -Path $transcript -Force | Out-Null

function Fail([string]$Message) { Write-Host "[FAIL] $Message" -ForegroundColor Red; $script:fail++ }
function Pass([string]$Message) { Write-Host "[PASS] $Message" -ForegroundColor Green }
function Info([string]$Message) { Write-Host "[INFO] $Message" -ForegroundColor Cyan }

function Read-EnvFile {
    $path = Join-Path $env:USERPROFILE ".hmdp\hmdp.env"
    $values = @{ DB_USER = "root"; DB_PASSWORD = ""; ADMIN_TOKEN = "" }
    if (Test-Path $path) {
        foreach ($line in Get-Content $path) {
            if ($line -match '^\s*DB_USER=(.*)$') { $values.DB_USER = $matches[1].Trim() }
            if ($line -match '^\s*DB_PASSWORD=(.*)$') { $values.DB_PASSWORD = $matches[1].Trim() }
            if ($line -match '^\s*ADMIN_TOKEN=(.*)$') { $values.ADMIN_TOKEN = $matches[1].Trim() }
        }
    }
    return $values
}

function Resolve-Exe([string]$Name, [string[]]$Candidates) {
    $cmd = Get-Command $Name -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    foreach ($c in $Candidates) { if (Test-Path $c) { return $c } }
    return $null
}

$mysql = Resolve-Exe "mysql" @(
    "C:\Program Files\MySQL\MySQL Server 8.0\bin\mysql.exe",
    "C:\Program Files\MySQL\MySQL Server 5.7\bin\mysql.exe")
$redisCli = Resolve-Exe "redis-cli" @(
    "C:\Program Files\Redis\redis-cli.exe",
    "C:\Program Files\Redis\redis-cli")
if (-not $mysql) { throw "未找到 mysql.exe" }
if (-not $redisCli) { throw "未找到 redis-cli" }

$envInfo = Read-EnvFile
if ((-not $AdminToken) -or ($AdminToken -eq "<ADMIN_TOKEN>")) {
    $AdminToken = $envInfo.ADMIN_TOKEN
}
$env:MYSQL_PWD = $envInfo.DB_PASSWORD

function Query([string]$Sql) {
    $output = & $mysql --host=127.0.0.1 --user=$($envInfo.DB_USER) --database=hmpd --skip-column-names --batch -e $Sql 2>&1
    if ($LASTEXITCODE -ne 0) { throw "SQL 失败：$output" }
    return ($output | Out-String).Trim()
}
function RedisGet([string]$Key) { return (& $redisCli -h 127.0.0.1 -p 6379 GET $Key 2>&1 | Out-String).Trim() }
function RedisSet([string]$Key, [string]$Value) { & $redisCli -h 127.0.0.1 -p 6379 SET $Key $Value | Out-Null }
function RedisDel([string]$Key) { & $redisCli -h 127.0.0.1 -p 6379 DEL $Key | Out-Null }

function New-Voucher([int]$Stock) {
    $payload = @{
        shopId = 1; title = "G2 证据 " + (Get-Date -Format "HHmmssfff"); subTitle = "g2"
        rules = "g2"; payValue = 1; actualValue = 10; type = 1; stock = $Stock
        beginTime = (Get-Date).AddMinutes(-1).ToString("yyyy-MM-dd HH:mm:ss")
        endTime = (Get-Date).AddDays(1).ToString("yyyy-MM-dd HH:mm:ss")
    } | ConvertTo-Json
    $resp = Invoke-RestMethod -Uri "$BaseUrl/api/voucher/seckill" -Method Post -ContentType "application/json" -Body $payload
    if (-not $resp.success) { throw "建券失败：$($resp.errorMsg)" }
    return [long]$resp.data
}

function Login {
    Invoke-RestMethod -Uri "$BaseUrl/api/user/code?phone=$Phone" -Method Post | Out-Null
    $code = RedisGet "login:code:$Phone"
    if (-not $code -or $code -eq "(nil)") {
        $log = Join-Path $Root "target\logs\hmdp.log"
        $match = Select-String -Path $log -Pattern "验证码：(\d{6})" | Select-Object -Last 1
        if ($match) { $code = $match.Matches[0].Groups[1].Value }
    }
    if (-not $code) { throw "无法获取验证码" }
    $body = @{ phone = $Phone; code = $code } | ConvertTo-Json
    $resp = Invoke-RestMethod -Uri "$BaseUrl/api/user/login" -Method Post -ContentType "application/json" -Body $body
    if (-not $resp.success) { throw "登录失败：$($resp.errorMsg)" }
    return @{ Token = $resp.data.accessToken; UserId = $resp.data.userId }
}

function Submit-Seckill([long]$VoucherId, [string]$Token) {
    # 需要真实 HTTP 状态码（202 表示已受理），Invoke-RestMethod 不返回状态码，改用 Invoke-WebRequest
    try {
        $resp = Invoke-WebRequest -Uri "$BaseUrl/api/voucher-order/seckill/$VoucherId" -Method Post `
            -Headers @{ Authorization = "Bearer $Token" } -UseBasicParsing
        $body = $null
        try { $body = $resp.Content | ConvertFrom-Json } catch { }
        return @{ Status = [int]$resp.StatusCode; Body = $body }
    } catch {
        $res = $_.Exception.Response
        $status = if ($res) { [int]$res.StatusCode } else { 0 }
        $body = $null
        if ($res) {
            try {
                $reader = New-Object System.IO.StreamReader($res.GetResponseStream())
                $body = $reader.ReadToEnd() | ConvertFrom-Json
            } catch { }
        }
        return @{ Status = $status; Body = $body }
    }
}

function Wait-OrderStatus([string]$RequestId, [string]$Token, [int]$Seconds, [string[]]$Targets) {
    $deadline = (Get-Date).AddSeconds($Seconds)
    $last = $null
    while ((Get-Date) -lt $deadline) {
        try {
            $r = Invoke-RestMethod -Uri "$BaseUrl/api/voucher-order/result/$RequestId" `
                -Headers @{ Authorization = "Bearer $Token" }
            if ($r.success -and $r.data) {
                $last = $r.data
                if ($Targets -contains $last.status) { return $last }
            }
        } catch { }
        Start-Sleep -Milliseconds 500
    }
    return $last
}

function AdminPost([string]$Path) {
    if (-not $AdminToken -or $AdminToken -eq "<ADMIN_TOKEN>") {
        throw "缺少 ADMIN_TOKEN：请在 %USERPROFILE%\.hmdp\hmdp.env 配置后重启，并用 -AdminToken 传入"
    }
    # 管理接口不在 Nginx 的 /api 反代内，直连 Java
    $resp = Invoke-RestMethod -Uri "http://127.0.0.1:8081$Path" -Method Post -Headers @{ "X-Admin-Token" = $AdminToken }
    if (-not $resp.success) {
        throw "管理接口失败 $Path：$($resp.errorMsg)"
    }
    return $resp
}

function AdminGet([string]$Path) {
    if (-not $AdminToken -or $AdminToken -eq "<ADMIN_TOKEN>") {
        throw "缺少 ADMIN_TOKEN"
    }
    return Invoke-RestMethod -Uri "http://127.0.0.1:8081$Path" -Method Get -Headers @{ "X-Admin-Token" = $AdminToken }
}

Info "证据日志：$transcript"
if ($AdminToken -eq "<ADMIN_TOKEN>") {
    Info "ADMIN_TOKEN 仍是占位符：fault / reconcile 两组会失败，请传入真实值"
}

# ---------------- 1. 重复点击 ----------------
if ($Group -eq "all" -or $Group -eq "repeat") {
    Info "== 1. 重复点击 =="
    $voucher = New-Voucher 10
    $auth = Login
    $ids = @()
    for ($i = 0; $i -lt 10; $i++) {
        $submit = Submit-Seckill $voucher $auth.Token
        if ($submit.Status -eq 202 -and $submit.Body.success) {
            $ids += $submit.Body.data.requestId
        }
        Start-Sleep -Milliseconds 650   # 避开每 IP 2/s 限流
    }
    $unique = @($ids | Select-Object -Unique)
    if ($unique.Count -eq 1) { Pass "10 次点击返回同一 requestId：$($unique[0])" }
    else { Fail "requestId 数量=$($unique.Count)，预期 1" }

    Start-Sleep -Seconds 2
    $orderCount = [int](Query "SELECT COUNT(1) FROM tb_voucher_order WHERE voucher_id=$voucher AND user_id=$($auth.UserId) AND status IN (1,2,3);")
    $redisStock = RedisGet "seckill:stock:$voucher"
    if ($orderCount -eq 1) { Pass "数据库只有 1 个有效订单" } else { Fail "有效订单数=$orderCount，预期 1" }
    if ($redisStock -eq "9") { Pass "Redis 库存 9（只扣一次）" } else { Fail "Redis 库存=$redisStock，预期 9" }
}

# ---------------- 2. 延迟取消 ----------------
if ($Group -eq "all" -or $Group -eq "timeout") {
    Info "== 2. 延迟取消（需要 SECKILL_TIMEOUT_DELAY_LEVEL=3）=="
    $voucher = New-Voucher 2
    $auth = Login
    $submit = Submit-Seckill $voucher $auth.Token
    if ($submit.Status -ne 202) { Fail "下单失败 HTTP=$($submit.Status)" }
    else {
        $created = Wait-OrderStatus $submit.Body.data.requestId $auth.Token 20 @("CREATED")
        if (-not $created -or $created.status -ne "CREATED") { Fail "未落单：$($created.status)" }
        else {
            Info "已落单 orderId=$($created.orderId)，等待 ${WaitSeconds}s 超时"
            Start-Sleep -Seconds $WaitSeconds
            $status = Query "SELECT status FROM tb_voucher_order WHERE id=$($created.orderId);"
            $mysqlStock = Query "SELECT stock FROM tb_seckill_voucher WHERE voucher_id=$voucher;"
            $redisStock = RedisGet "seckill:stock:$voucher"
            if ($status -eq "4") { Pass "超时订单已取消 status=4" } else { Fail "订单状态=$status，预期 4" }
            if ($mysqlStock -eq "2" -and $redisStock -eq "2") { Pass "库存只回补一次（MySQL/Redis=2）" }
            else { Fail "库存回补异常 MySQL=$mysqlStock Redis=$redisStock" }
        }
    }

    # 已支付不被误取消
    $voucher2 = New-Voucher 1
    $submit2 = Submit-Seckill $voucher2 $auth.Token
    if ($submit2.Status -eq 202) {
        $created2 = Wait-OrderStatus $submit2.Body.data.requestId $auth.Token 20 @("CREATED")
        if ($created2 -and $created2.orderId) {
            Query "UPDATE tb_voucher_order SET status=2, pay_time=NOW(3) WHERE id=$($created2.orderId);" | Out-Null
            Info "模拟已支付 orderId=$($created2.orderId)，等待下一轮超时"
            Start-Sleep -Seconds $WaitSeconds
            $status2 = Query "SELECT status FROM tb_voucher_order WHERE id=$($created2.orderId);"
            if ($status2 -eq "2") { Pass "已支付订单未被取消" } else { Fail "已支付订单状态=$status2" }
        } else { Fail "第二个订单未落单" }
    }
}

# ---------------- 3. 故障注入 ----------------
if ($Group -eq "all" -or $Group -eq "fault") {
    Info "== 3. 消费者暂停/恢复 + 重复投递 =="
    if (-not $AdminToken) {
        Fail "缺少 ADMIN_TOKEN，跳过故障注入"
    } else {
        $voucher = New-Voucher 5
        $auth = Login
        $state = AdminGet "/admin/seckill/consumers?group=hmdp-order-consumer"
        Info "消费者状态：$($state.data | ConvertTo-Json -Compress)"
        AdminPost "/admin/seckill/consumers/suspend?group=hmdp-order-consumer" | Out-Null
        # suspend 只置 pause=true，已经挂起的 long-poll 仍可能带回新消息；
        # Broker 默认 long-poll 上限 15 秒，这里等 25 秒让在途请求全部过期
        Info "已暂停消费者，等待在途 long-poll 过期（25s）"
        Start-Sleep -Seconds 25
        $submit = Submit-Seckill $voucher $auth.Token
        if ($submit.Status -ne 202) { Fail "消费者暂停时下单 HTTP=$($submit.Status)" }
        else {
            $rid = $submit.Body.data.requestId
            Start-Sleep -Seconds 5
            $orders = [int](Query "SELECT COUNT(1) FROM tb_voucher_order WHERE request_id='$rid';")
            if ($orders -eq 0) { Pass "消费者暂停期间未落单（消息仍在队列）" } else { Fail "消费者暂停期间仍落单 $orders 条" }

            AdminPost "/admin/seckill/consumers/resume?group=hmdp-order-consumer" | Out-Null
            $done = Wait-OrderStatus $rid $auth.Token 40 @("CREATED", "FAILED", "CANCELLED")
            if ($done.status -eq "CREATED") { Pass "消费者恢复后完成落单" } else { Fail "恢复后状态=$($done.status)" }

            $redeliver = AdminPost "/admin/seckill/redeliver?requestId=$rid"
            Start-Sleep -Seconds 3
            $ordersAfter = [int](Query "SELECT COUNT(1) FROM tb_voucher_order WHERE request_id='$rid';")
            $consumeLog = [int](Query "SELECT COUNT(1) FROM tb_message_consume_log WHERE event_id='$rid' AND consumer_group='hmdp-order-consumer';")
            if ($ordersAfter -eq 1) { Pass "重复投递后仍只有 1 个订单" } else { Fail "重复投递后订单数=$ordersAfter" }
            if ($consumeLog -eq 1) { Pass "消费幂等日志只有 1 条" } else { Fail "消费日志条数=$consumeLog" }
        }
    }

    if (-not $SkipBrokerPause) {
        Info "== 3.1 Broker 暂停（docker pause）=="
        $docker = Get-Command docker -ErrorAction SilentlyContinue
        if (-not $docker) {
            Info "未找到 docker，跳过 Broker 暂停"
        } else {
            $voucher = New-Voucher 5
            $auth = Login
            $oldEap = $ErrorActionPreference
            $ErrorActionPreference = "Continue"
            try {
                & docker pause hmdp-rocketmq-broker | Out-Null
                Start-Sleep -Seconds 1
                $submit = Submit-Seckill $voucher $auth.Token
                Info "Broker 暂停时接单 HTTP=$($submit.Status)"
                if ($submit.Status -eq 503) { Pass "Broker 不可用时明确失败 503" }
                elseif ($submit.Status -eq 202) { Pass "Broker 不可用时进入排队/未知 202" }
                else { Fail "Broker 不可用时 HTTP=$($submit.Status)" }
            } finally {
                & docker unpause hmdp-rocketmq-broker | Out-Null
                $ErrorActionPreference = $oldEap
            }
            Start-Sleep -Seconds 3
            if ($submit.Status -eq 202) {
                $rid = $submit.Body.data.requestId
                $done = Wait-OrderStatus $rid $auth.Token 60 @("CREATED", "FAILED", "CANCELLED")
                if ($done) { Pass "Broker 恢复后请求收敛为 $($done.status)" } else { Fail "Broker 恢复后请求未收敛" }
            }
            Start-Sleep -Seconds 2
            $mysqlStock = Query "SELECT stock FROM tb_seckill_voucher WHERE voucher_id=$voucher;"
            $orders = [int](Query "SELECT COUNT(1) FROM tb_voucher_order WHERE voucher_id=$voucher AND status IN (1,2,3);")
            $redisStock = RedisGet "seckill:stock:$voucher"
            if (($orders -eq 1 -and $mysqlStock -eq "4" -and $redisStock -eq "4") -or
                ($orders -eq 0 -and $mysqlStock -eq "5" -and $redisStock -eq "5")) {
                Pass "Broker 暂停后库存与订单一致（orders=$orders stock=$mysqlStock redis=$redisStock）"
            } else {
                Fail "Broker 暂停后不一致 orders=$orders mysql=$mysqlStock redis=$redisStock"
            }
        }
    }
}

# ---------------- 4. 对账 ----------------
if ($Group -eq "all" -or $Group -eq "reconcile") {
    Info "== 4. 对账差异注入 =="
    if (-not $AdminToken) {
        Fail "缺少 ADMIN_TOKEN，跳过对账注入"
    } else {
        $voucher = New-Voucher 10
        $mysqlStock = Query "SELECT stock FROM tb_seckill_voucher WHERE voucher_id=$voucher;"

        RedisSet "seckill:stock:$voucher" ([string]([int]$mysqlStock - 1))
        AdminPost "/admin/seckill/reconcile/run" | Out-Null
        Start-Sleep -Seconds 2
        $low = Query "SELECT diff_type, action FROM tb_reconcile_log WHERE voucher_id=$voucher ORDER BY id DESC LIMIT 1;"
        $redisNow = RedisGet "seckill:stock:$voucher"
        if ($low -match "REDIS_LOW`tAUTO_INCR" -and $redisNow -eq $mysqlStock) { Pass "REDIS_LOW 自动回补到 MySQL" }
        else { Fail "REDIS_LOW 处理异常 log=$low redis=$redisNow mysql=$mysqlStock" }

        RedisSet "seckill:stock:$voucher" ([string]([int]$mysqlStock + 1))
        AdminPost "/admin/seckill/reconcile/run" | Out-Null
        Start-Sleep -Seconds 2
        $high = Query "SELECT diff_type, action FROM tb_reconcile_log WHERE voucher_id=$voucher ORDER BY id DESC LIMIT 1;"
        $redisNow = RedisGet "seckill:stock:$voucher"
        if ($high -match "REDIS_HIGH`tALERT" -and $redisNow -eq ([string]([int]$mysqlStock + 1))) { Pass "REDIS_HIGH 只告警不自动扣减" }
        else { Fail "REDIS_HIGH 处理异常 log=$high redis=$redisNow" }

        RedisDel "seckill:stock:$voucher"
        $afterDel = RedisGet "seckill:stock:$voucher"
        if ($afterDel -ne "(nil)" -and $afterDel -ne "") {
            Fail "删除 Redis 库存 key 失败，当前值=$afterDel"
        } else {
            Info "库存 key 已删除，触发对账"
        }
        AdminPost "/admin/seckill/reconcile/run" | Out-Null
        Start-Sleep -Seconds 2
        $missing = Query "SELECT diff_type, action FROM tb_reconcile_log WHERE voucher_id=$voucher ORDER BY id DESC LIMIT 1;"
        $redisNow = RedisGet "seckill:stock:$voucher"
        if ($missing -match "MISSING`tREBUILT" -and $redisNow -eq $mysqlStock) { Pass "库存 key 缺失可自动重建" }
        else { Fail "MISSING 处理异常 log=$missing redis=$redisNow mysql=$mysqlStock" }

        # 清理：恢复 Redis 到 MySQL
        RedisSet "seckill:stock:$voucher" $mysqlStock

        # 结果缓存丢失后回源
        $auth = Login
        $submit = Submit-Seckill $voucher $auth.Token
        if ($submit.Status -eq 202) {
            $created = Wait-OrderStatus $submit.Body.data.requestId $auth.Token 20 @("CREATED")
            if ($created) {
                RedisDel "seckill:request:$($created.requestId)"
                RedisDel "seckill:reqmap:$($auth.UserId):$voucher"
                $again = Invoke-RestMethod -Uri "$BaseUrl/api/voucher-order/result/$($created.requestId)" `
                    -Headers @{ Authorization = "Bearer $($auth.Token)" }
                if ($again.success -and $again.data.status -eq "CREATED" -and
                    $again.data.orderId -eq $created.orderId) {
                    Pass "Redis 请求缓存丢失后结果接口回源正确"
                } else {
                    Fail "Redis 丢失后结果异常：$($again.data | ConvertTo-Json -Compress)"
                }
            } else {
                Fail "结果缓存测试的订单未落单"
            }
        } else {
            Fail "结果缓存测试下单失败 HTTP=$($submit.Status)"
        }
    }
}

if ($Group -eq "all") {
    Info "2000 并发压测未在本脚本执行。修复后的命令："
    Info '  $env:TOKENS="<token1>,<token2>,..."; $env:VOUCHER_ID="<id>"; k6 run loadtest/seckill.js'
}

Stop-Transcript | Out-Null
Write-Host ""
if ($script:fail -gt 0) {
    Write-Host "G2 证据检查未通过：$($script:fail) 项失败；日志：$transcript" -ForegroundColor Red
    exit 1
}
Write-Host "===== G2 证据检查通过；日志：$transcript =====" -ForegroundColor Green
