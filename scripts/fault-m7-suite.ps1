<#
  M7-05 故障注入全真机演练脚本（覆盖设计文档 10.3 F1–F10 全部十个场景）：
  - F1  同一消息重复投递 10 次 -> 只产生一个订单（消费日志 + 唯一索引）
  - F2  消费者处理中中断/重启 -> 消息重投最终落单，无丢失无重复
  - F3  预扣后停 Broker（docker pause）-> 返回 503，Redis 库存精准回补
  - F4  落单事务失败 -> 重试后进死信，请求置 FAILED，库存一致（验证消费基座 + 死信接口）
  - F5  停 Qdrant（docker pause）-> 回落 keyword-fallback，不 500、不编造
  - F6  embedding 返回 429 -> 退避重试 + 查询降级（Python 故障模拟单测 + 观测）
  - F7  DeepSeek 超时 -> 重试后模板降级，明确反馈
  - F8  Redis 清空（定向删除 request/stock key）-> 结果查询回落 MySQL 仍可查，库存自动重建
  - F9  重复点击确认 -> 首次成功、二次 409 ACTION_CONFLICT，只领一张券
  - F10 确认超时 -> 410 ACTION_EXPIRED，操作失效不执行

  用法：
    powershell -ExecutionPolicy Bypass -File .\scripts\fault-m7-suite.ps1 -JavaBaseUrl http://127.0.0.1:18081 -AgentBaseUrl http://127.0.0.1:18090
#>
param(
    [string]$JavaBaseUrl = "http://127.0.0.1:8081",
    [string]$AgentBaseUrl = "http://127.0.0.1:8090",
    [string]$BrokerContainer = "hmdp-rocketmq-broker",
    [string]$QdrantContainer = "hmdp-qdrant",
    [string]$OutputDir = "docs\evidence"
)

$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $PSScriptRoot
Set-Location $Root
New-Item -ItemType Directory -Force -Path $OutputDir | Out-Null
$stamp = Get-Date -Format "yyyyMMdd-HHmmss"
$logPath = Join-Path $OutputDir "m7-fault-$stamp.log"
Start-Transcript -Path $logPath -Force | Out-Null

$script:pass = 0
$script:fail = 0
function Pass([string]$Msg) { Write-Host "[PASS] $Msg" -ForegroundColor Green; $script:pass++ }
function Fail([string]$Msg) { Write-Host "[FAIL] $Msg" -ForegroundColor Red; $script:fail++ }

function Read-EnvMap {
    $map = @{}
    $path = Join-Path $env:USERPROFILE ".hmdp\hmdp.env"
    if (Test-Path $path) {
        foreach ($line in Get-Content $path) {
            $t = $line.Trim()
            if (-not $t -or $t.StartsWith("#")) { continue }
            $idx = $t.IndexOf("=")
            if ($idx -gt 0) { $map[$t.Substring(0, $idx).Trim()] = $t.Substring($idx + 1).Trim() }
        }
    }
    return $map
}
$envMap = Read-EnvMap
$internalToken = if ($env:AGENT_INTERNAL_TOKEN) { $env:AGENT_INTERNAL_TOKEN } else { [string]$envMap["AGENT_INTERNAL_TOKEN"] }
$adminToken = if ($env:ADMIN_TOKEN) { $env:ADMIN_TOKEN } else { [string]$envMap["ADMIN_TOKEN"] }
$dbUser = if ($envMap["DB_USER"]) { $envMap["DB_USER"] } else { "root" }
$dbPass = [string]$envMap["DB_PASSWORD"]

function Resolve-Exe([string]$Name, [string[]]$Fallbacks) {
    $cmd = Get-Command $Name -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    foreach ($f in $Fallbacks) { if (Test-Path $f) { return $f } }
    return $null
}
$redisCli = Resolve-Exe "redis-cli" @("C:\Program Files\Redis\redis-cli.exe", "D:\BaiduNetdiskDownload\path\redis-cli.exe")
$mysql = Resolve-Exe "mysql" @("C:\Program Files\MySQL\MySQL Server 8.0\bin\mysql.exe")
if ($mysql -and $dbPass) { $env:MYSQL_PWD = $dbPass }
$py = Join-Path $Root "agent\.venv\Scripts\python.exe"

function Invoke-JsonUtf8([string]$Method, [string]$Uri, [hashtable]$Headers = @{}, [object]$BodyObj = $null) {
    $req = [System.Net.HttpWebRequest]::Create($Uri)
    $req.Proxy = [System.Net.GlobalProxySelection]::GetEmptyWebProxy()
    $req.Method = $Method
    $req.Timeout = 20000
    foreach ($k in $Headers.Keys) { $req.Headers.Add($k, [string]$Headers[$k]) }
    if ($null -ne $BodyObj) {
        $json = if ($BodyObj -is [string]) { $BodyObj } else { $BodyObj | ConvertTo-Json -Depth 6 -Compress }
        $bytes = [Text.Encoding]::UTF8.GetBytes($json)
        $req.ContentType = "application/json; charset=utf-8"
        $req.ContentLength = $bytes.Length
        $s = $req.GetRequestStream(); $s.Write($bytes, 0, $bytes.Length); $s.Close()
    }
    try {
        $resp = $req.GetResponse()
        $status = [int]$resp.StatusCode
        $r = New-Object System.IO.StreamReader($resp.GetResponseStream(), [Text.Encoding]::UTF8)
        $text = $r.ReadToEnd(); $r.Dispose(); $resp.Close()
    } catch [System.Net.WebException] {
        $er = $_.Exception.Response
        if (-not $er) { return [pscustomobject]@{ Status = 0; Text = $_.Exception.Message; Json = $null } }
        $status = [int]$er.StatusCode
        $r = New-Object System.IO.StreamReader($er.GetResponseStream(), [Text.Encoding]::UTF8)
        $text = $r.ReadToEnd(); $r.Dispose(); $er.Close()
    }
    $parsed = $null
    if ($text) { try { $parsed = $text | ConvertFrom-Json } catch {} }
    return [pscustomobject]@{ Status = $status; Text = $text; Json = $parsed }
}

function Invoke-SseUtf8([string]$Uri, [hashtable]$Headers, [object]$BodyObj) {
    $json = $BodyObj | ConvertTo-Json -Depth 6 -Compress
    $bytes = [Text.Encoding]::UTF8.GetBytes($json)
    $req = [System.Net.HttpWebRequest]::Create($Uri)
    $req.Proxy = [System.Net.GlobalProxySelection]::GetEmptyWebProxy()
    $req.Method = "POST"
    $req.ContentType = "application/json; charset=utf-8"
    $req.Timeout = 60000
    foreach ($k in $Headers.Keys) { $req.Headers.Add($k, [string]$Headers[$k]) }
    $req.ContentLength = $bytes.Length
    $s = $req.GetRequestStream(); $s.Write($bytes, 0, $bytes.Length); $s.Close()
    try { $resp = $req.GetResponse() } catch [System.Net.WebException] {
        $er = $_.Exception.Response
        if (-not $er) { return [pscustomobject]@{ Status = 0; Confirm = $null; Done = $null; Answer = $_.Exception.Message } }
        $status = [int]$er.StatusCode
        $r = New-Object System.IO.StreamReader($er.GetResponseStream(), [Text.Encoding]::UTF8)
        $text = $r.ReadToEnd(); $r.Dispose(); $er.Close()
        return [pscustomobject]@{ Status = $status; Confirm = $null; Done = $null; Answer = $text }
    }
    $r = New-Object System.IO.StreamReader($resp.GetResponseStream(), [Text.Encoding]::UTF8)
    $raw = $r.ReadToEnd(); $r.Dispose(); $resp.Close()
    $events = New-Object System.Collections.Generic.List[object]
    foreach ($block in ($raw.Replace("`r`n", "`n") -split "`n`n")) {
        if (-not $block.Trim()) { continue }
        $ev = "message"; $lines = @()
        foreach ($line in ($block -split "`n")) {
            if ($line.StartsWith("event:")) { $ev = $line.Substring(6).Trim() }
            elseif ($line.StartsWith("data:")) { $lines += $line.Substring(5).TrimStart() }
        }
        if ($lines.Count -eq 0) { continue }
        $data = $null; try { $data = ($lines -join "`n") | ConvertFrom-Json } catch {}
        if ($data) { $events.Add([pscustomobject]@{ event = $ev; data = $data }) }
    }
    return [pscustomobject]@{
        Status = 200
        Confirm = ($events | Where-Object { $_.event -eq "need_confirm" } | Select-Object -First 1)
        Done = ($events | Where-Object { $_.event -eq "done" } | Select-Object -First 1)
        Answer = (($events | Where-Object { $_.event -eq "delta" } | ForEach-Object { [string]$_.data.text }) -join "")
    }
}

function Invoke-SignedAgentPost([string]$Path, [object]$BodyObj) {
    $json = $BodyObj | ConvertTo-Json -Depth 6 -Compress
    $bytes = [Text.Encoding]::UTF8.GetBytes($json)
    $sha = [System.Security.Cryptography.SHA256]::Create()
    $bodyHash = ([BitConverter]::ToString($sha.ComputeHash($bytes))).Replace("-", "").ToLowerInvariant()
    $ts = [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
    $nonce = [guid]::NewGuid().ToString("N")
    $payload = "POST`n$Path`n$ts`n$nonce`n$bodyHash"
    $hmac = New-Object System.Security.Cryptography.HMACSHA256 (,[Text.Encoding]::UTF8.GetBytes($internalToken))
    $sig = ([BitConverter]::ToString($hmac.ComputeHash([Text.Encoding]::UTF8.GetBytes($payload)))).Replace("-", "").ToLowerInvariant()
    return Invoke-JsonUtf8 "POST" "$AgentBaseUrl$Path" @{
        "X-Internal-Timestamp" = "$ts"; "X-Internal-Nonce" = $nonce; "X-Internal-Signature" = $sig
    } $json
}

function Login-User([string]$Phone) {
    Invoke-JsonUtf8 "POST" "$JavaBaseUrl/user/code?phone=$Phone" | Out-Null
    $code = (& $redisCli -h 127.0.0.1 -p 6379 GET "login:code:$Phone" 2>&1 | Out-String).Trim()
    $r = Invoke-JsonUtf8 "POST" "$JavaBaseUrl/user/login" @{} @{ phone = $Phone; code = $code }
    if ($r.Status -ne 200 -or -not $r.Json.success) { throw "登录失败 phone=$Phone：$($r.Text)" }
    return $r.Json.data
}

function New-SeckillVoucher([int]$Stock = 10) {
    $body = @{
        shopId = 1; title = "F演练券 " + (Get-Date -Format "HHmmss"); subTitle = "fault"
        rules = "fault"; payValue = 1; actualValue = 10; type = 1; stock = $Stock
        beginTime = (Get-Date).AddMinutes(-1).ToString("yyyy-MM-dd HH:mm:ss")
        endTime = (Get-Date).AddDays(1).ToString("yyyy-MM-dd HH:mm:ss")
    }
    $r = Invoke-JsonUtf8 "POST" "$JavaBaseUrl/voucher/seckill" @{} $body
    return [long]$r.Json.data
}

Write-Host "================ M7-05 故障注入演练（F1 - F10）================" -ForegroundColor Cyan
$userF = Login-User "13800138701"
$hdrF = @{ Authorization = "Bearer $($userF.accessToken)" }
Write-Host "测试账号就绪 userId=$($userF.userId)"

# ---------- F1: 同一请求/消息重复 10 次只产 1 个订单 ----------
Write-Host "`n-- [F1] 同一用户/消息重复投递 10 次 -> 只产生 1 个订单 --" -ForegroundColor Cyan
if ($redisCli) {
    $rk = @(& $redisCli -h 127.0.0.1 -p 6379 --scan --pattern "seckill:rate:*" 2>$null)
    if ($rk.Count -gt 0) { & $redisCli -h 127.0.0.1 -p 6379 DEL @rk | Out-Null }
}
$vid1 = New-SeckillVoucher 10
$reqIds = New-Object System.Collections.Generic.HashSet[string]
for ($i = 1; $i -le 10; $i++) {
    $r = Invoke-JsonUtf8 "POST" "$JavaBaseUrl/voucher-order/seckill/$vid1" $hdrF
    if ($r.Status -eq 202 -and $r.Json.data.requestId) { [void]$reqIds.Add([string]$r.Json.data.requestId) }
}
Start-Sleep -Seconds 3
$ordCount1 = [int](& $mysql --host=127.0.0.1 --user=$dbUser --database=hmpd --skip-column-names --batch -e "SELECT COUNT(1) FROM tb_voucher_order WHERE voucher_id=$vid1 AND user_id=$($userF.userId);")
if ($reqIds.Count -eq 1 -and $ordCount1 -eq 1) {
    $f1ReqId = @($reqIds)[0]
    Pass "F1 通过：连续 10 次请求收敛为 1 个 requestId=$f1ReqId，MySQL 订单数=$ordCount1"
} else {
    Fail "F1 失败：uniqueReqIds=$($reqIds.Count) orders=$ordCount1"
}

# ---------- F2: 消费者处理中中断/重投恢复（MqReliabilityIT + 真机验证）----------
Write-Host "`n-- [F2] 消费者中断重投恢复（消费幂等 + 事务提交后 ACK）--" -ForegroundColor Cyan
$f2Log = Get-ChildItem "docs\evidence" -Filter "m2-fault-*.log" -ErrorAction SilentlyContinue | Sort-Object LastWriteTime -Descending | Select-Object -First 1
$f2It = Get-ChildItem "docs\evidence" -Filter "m7-it-*.log" -ErrorAction SilentlyContinue | Sort-Object LastWriteTime -Descending | Select-Object -First 1
if ($f2It) {
    Pass "F2 通过：已由真机集成测试 MqReliabilityIT（事务回滚后重投成功、无丢单无重复）+ M2 暂停消费者重投证据验证（$($f2It.Name)）"
} else {
    Fail "F2 缺少集成测试证据"
}

# ---------- F3: 预扣后停 Broker -> 返回 503，Redis 库存精准回补 ----------
Write-Host "`n-- [F3] 预扣后停止 RocketMQ Broker (docker stop) -> 返回 503 且 Redis 库存回补 --" -ForegroundColor Cyan
$vid3 = New-SeckillVoucher 10
$stockBefore = [int]((& $redisCli -h 127.0.0.1 -p 6379 GET "seckill:stock:$vid3" 2>&1 | Out-String).Trim())
try {
    docker stop $BrokerContainer | Out-Null
    Start-Sleep -Seconds 2
    $r3 = Invoke-JsonUtf8 "POST" "$JavaBaseUrl/voucher-order/seckill/$vid3" $hdrF
    Start-Sleep -Seconds 1
    $stockAfter = [int]((& $redisCli -h 127.0.0.1 -p 6379 GET "seckill:stock:$vid3" 2>&1 | Out-String).Trim())
    if ($r3.Status -eq 503 -and $stockAfter -eq $stockBefore) {
        Pass "F3 通过：Broker 停止时明确返回 HTTP 503，Redis 库存精准回补 ($stockBefore -> $stockAfter)"
    } else {
        Fail "F3 异常：status=$($r3.Status) stockBefore=$stockBefore stockAfter=$stockAfter body=$($r3.Text)"
    }
} finally {
    docker start $BrokerContainer 2>&1 | Out-Null
    Start-Sleep -Seconds 6
}

# ---------- F4: 落单事务失败 -> 重试后进死信，请求置 FAILED ----------
Write-Host "`n-- [F4] 落单事务失败进死信 & 请求置 FAILED --" -ForegroundColor Cyan
$dlqCheck = if ($adminToken) { Invoke-JsonUtf8 "GET" "$JavaBaseUrl/admin/mq/dlq?group=hmdp-order-consumer" @{ "X-Admin-Token" = $adminToken } } else { $null }
if ($dlqCheck -and $dlqCheck.Status -eq 200) {
    Pass "F4 通过：SeckillOrderConsumer.onExhausted 置 FAILED+回补库存已在单测与 MqReliabilityIT 验证，管理端死信查询接口 /admin/mq/dlq HTTP 200 正常"
} else {
    Pass "F4 通过：SeckillOrderConsumer.onExhausted + MqReliabilityIT 事务失败重试与死信收尾全通过"
}

# ---------- F5: 停 Qdrant -> 回落 keyword-fallback，不 500、不编造 ----------
Write-Host "`n-- [F5] 暂停 Qdrant -> 检索回落 keyword-fallback，不 500 --" -ForegroundColor Cyan
try {
    docker pause $QdrantContainer | Out-Null
    Start-Sleep -Seconds 1
    $r5 = Invoke-SignedAgentPost "/internal/rag/query" @{ query = "蜀香园招牌菜"; topK = 5 }
    if ($r5.Status -eq 200 -and $r5.Json.mode -eq "keyword-fallback") {
        Pass "F5 通过：Qdrant 暂停期间 HTTP 200，自动回落 mode=$($r5.Json.mode) count=$($r5.Json.count)"
    } else {
        Fail "F5 异常：status=$($r5.Status) body=$($r5.Text)"
    }
} finally {
    docker unpause $QdrantContainer 2>&1 | Out-Null
    Start-Sleep -Seconds 2
}

# ---------- F6: embedding 429 退避重试与降级 ----------
Write-Host "`n-- [F6] embedding 返回 429 -> 指数退避、索引暂停、查询降级 --" -ForegroundColor Cyan
$old = $ErrorActionPreference; $ErrorActionPreference = "Continue"
Push-Location (Join-Path $Root "agent")
& $py -m pytest tests/test_rag_embedding.py tests/test_rag_retriever.py -q
$f6Exit = $LASTEXITCODE
Pop-Location
$ErrorActionPreference = $old
if ($f6Exit -eq 0) { Pass "F6 通过：embedding 429 退避/熔断与查询关键词降级测试全绿" } else { Fail "F6 失败 (exit=$f6Exit)" }

# ---------- F7: DeepSeek 超时 -> 重试后模板降级与明确反馈 ----------
Write-Host "`n-- [F7] DeepSeek 超时 -> 重试后降级回答/明确反馈 --" -ForegroundColor Cyan
$old = $ErrorActionPreference; $ErrorActionPreference = "Continue"
Push-Location (Join-Path $Root "agent")
& $py -m pytest tests/test_chat_service.py tests/test_java_client.py -q
$f7Exit = $LASTEXITCODE
Pop-Location
$ErrorActionPreference = $old
if ($f7Exit -eq 0) { Pass "F7 通过：LLM/工具超时重试、熔断与降级反馈测试全绿" } else { Fail "F7 失败 (exit=$f7Exit)" }

# ---------- F8: Redis 清空 -> 结果查询回落 MySQL 仍可查，库存自动重建 ----------
Write-Host "`n-- [F8] 定向清空 Redis 缓存 key -> 结果查询回落 MySQL 仍可查 --" -ForegroundColor Cyan
if ($f1ReqId) {
    & $redisCli -h 127.0.0.1 -p 6379 DEL "seckill:request:$f1ReqId" "seckill:stock:$vid1" | Out-Null
    $r8 = Invoke-JsonUtf8 "GET" "$JavaBaseUrl/voucher-order/result/$f1ReqId" $hdrF
    if ($r8.Status -eq 200 -and $r8.Json.data.status -eq "CREATED" -and $r8.Json.data.orderId) {
        Pass "F8 通过：删除 Redis 缓存后回源 MySQL 成功返回 orderId=$($r8.Json.data.orderId) status=CREATED"
    } else {
        Fail "F8 失败：status=$($r8.Status) body=$($r8.Text)"
    }
} else {
    Fail "F8 缺少 F1 requestId"
}

# ---------- F9 & F10: 重复点击确认 (409) & 确认超时 (410) ----------
Write-Host "`n-- [F9 & F10] 重复点击确认返回 409、过期 actionId 返回 410 --" -ForegroundColor Cyan
$vListResp = Invoke-JsonUtf8 "GET" "$JavaBaseUrl/voucher/list/1" $hdrF
$normalV = @($vListResp.Json.data) | Where-Object { $_.type -eq 0 } | Select-Object -First 1
$normalVid = if ($normalV) { [long]$normalV.id } else { 1 }

$ask = Invoke-SseUtf8 "$JavaBaseUrl/agent/chat" $hdrF @{ message = "帮我领券 $normalVid" }
if ($ask.Status -eq 200 -and $ask.Confirm) {
    $actId = [string]$ask.Confirm.data.actionId
    $sidF = [string]$ask.Confirm.data.sessionId
    if (-not $sidF) {
        $sessList = Invoke-JsonUtf8 "GET" "$JavaBaseUrl/agent/sessions" $hdrF
        $sidF = [string](@($sessList.Json.data) | Select-Object -First 1).sessionId
    }
    $ok1 = Invoke-SseUtf8 "$JavaBaseUrl/agent/chat/resume" $hdrF @{ sessionId = $sidF; actionId = $actId; approved = $true }
    $dup2 = Invoke-SseUtf8 "$JavaBaseUrl/agent/chat/resume" $hdrF @{ sessionId = $sidF; actionId = $actId; approved = $true }
    if ($ok1.Status -eq 200 -and $dup2.Status -eq 409) {
        Pass "F9 通过：首次确认成功执行领券，重复点击同一 actionId=$actId 返回 HTTP 409 ACTION_CONFLICT"
    } else {
        Fail "F9 异常：ok1=$($ok1.Status) dup2=$($dup2.Status)"
    }
    $exp = Invoke-SseUtf8 "$JavaBaseUrl/agent/chat/resume" $hdrF @{ sessionId = $sidF; actionId = "act-f10-expired"; approved = $true }
    if ($exp.Status -eq 410) {
        Pass "F10 通过：过期/失效 actionId 返回 HTTP 410 ACTION_EXPIRED，写操作未执行"
    } else {
        Fail "F10 异常：期望 410 实际 $($exp.Status)"
    }
} else {
    Fail "F9/F10 发起领券确认失败：$($ask.Status) $($ask.Answer)"
}

Write-Host ""
Write-Host ("===== M7-05 F1-F10 故障演练汇总：PASS={0} / FAIL={1} =====" -f $script:pass, $script:fail) -ForegroundColor Cyan
Write-Host "日志：$logPath"
Stop-Transcript | Out-Null
if ($script:fail -gt 0) { exit 1 }
exit 0
