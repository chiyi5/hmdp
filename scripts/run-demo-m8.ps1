<#
  M8-01 五分钟演示全流程自动化演练脚本（对应设计文档 10.5）

  严格演练 6 步完整流程：
  Step 1. 登录（获取验证码 → 登录 JWT，并验证首页/聊天页可达）
  Step 2. 推荐对话（「附近人均 120 以内的火锅」→ 校验 tool_start/tool_end + shop_list 结构化卡片）
  Step 3. RAG 评价问答（「103茶餐厅有什么招牌菜和探店评价？」→ 校验 sources 来源胶囊与 [n] 引用编号）
  Step 4. 领券确认流（「帮我领券 1」→ need_confirm → 确认恢复 → voucher_result 卡片 + DB 落库）
  Step 5. 秒杀排队流（「帮我秒杀券 <id>」→ need_confirm → 确认恢复 → order_status 卡片 + 轮询落单 CREATED）
  Step 6. 幂等重复点击 + 日志同 requestId/traceId 核对 + 三方一致性核对（MySQL/Redis/订单）

  支持 -Repeat 3 连续演示 3 次（每次先调用 reset-demo.ps1 一键重置数据），满足 M8-01「连续演示 3 次不翻车」验收标准。

  用法：
    powershell -ExecutionPolicy Bypass -File .\scripts\run-demo-m8.ps1
    powershell -ExecutionPolicy Bypass -File .\scripts\run-demo-m8.ps1 -Repeat 3
#>
param(
    [string]$JavaBaseUrl = "http://127.0.0.1:8081",
    [string]$AgentBaseUrl = "http://127.0.0.1:8090",
    [string]$NginxBaseUrl = "http://127.0.0.1:8080",
    [string]$DemoPhone = "13800138800",
    [int]$Repeat = 3,
    [string]$AdminToken = $env:ADMIN_TOKEN,
    [string]$OutputDir = "docs\evidence",
    [switch]$SkipReset
)

$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $PSScriptRoot
Set-Location $Root
New-Item -ItemType Directory -Force -Path $OutputDir | Out-Null

$stamp = Get-Date -Format "yyyyMMdd-HHmmss"
$logPath = Join-Path $OutputDir "m8-demo-${Repeat}runs-$stamp.log"
Start-Transcript -Path $logPath -Force | Out-Null

$script:pass = 0
$script:fail = 0
function Pass([string]$Msg) { Write-Host "[PASS] $Msg" -ForegroundColor Green; $script:pass++ }
function Fail([string]$Msg) { Write-Host "[FAIL] $Msg" -ForegroundColor Red; $script:fail++ }
function Info([string]$Msg) { Write-Host "[INFO] $Msg" -ForegroundColor Cyan }

if (-not $AdminToken) {
    $envFile = Join-Path $env:USERPROFILE ".hmdp\hmdp.env"
    if (Test-Path $envFile) {
        foreach ($line in Get-Content $envFile) {
            if ($line -match '^\s*ADMIN_TOKEN\s*=\s*(.+)$') {
                $AdminToken = $matches[1].Trim().Trim('"').Trim("'")
                break
            }
        }
    }
}

function Resolve-RedisCli {
    $cmd = Get-Command redis-cli -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    foreach ($c in @("C:\Program Files\Redis\redis-cli.exe", "C:\Program Files\Redis\redis-cli")) {
        if (Test-Path $c) { return $c }
    }
    return $null
}
$redisCli = Resolve-RedisCli
if (-not $redisCli) { throw "未找到 redis-cli" }

function Invoke-JsonUtf8([string]$Method, [string]$Uri, [hashtable]$Headers = @{}, [object]$BodyObj = $null) {
    $req = [System.Net.HttpWebRequest]::Create($Uri)
    $req.Proxy = [System.Net.GlobalProxySelection]::GetEmptyWebProxy()
    $req.Method = $Method
    $req.Timeout = 30000
    $req.ReadWriteTimeout = 30000
    foreach ($k in $Headers.Keys) { $req.Headers.Add($k, [string]$Headers[$k]) }
    if ($null -ne $BodyObj) {
        $json = if ($BodyObj -is [string]) { $BodyObj } else { $BodyObj | ConvertTo-Json -Depth 6 -Compress }
        $bytes = [Text.Encoding]::UTF8.GetBytes($json)
        $req.ContentType = "application/json; charset=utf-8"
        $req.ContentLength = $bytes.Length
        $s = $req.GetRequestStream()
        $s.Write($bytes, 0, $bytes.Length)
        $s.Close()
    }
    try {
        $resp = $req.GetResponse()
        $status = [int]$resp.StatusCode
        $respTrace = $resp.Headers["X-Trace-Id"]
        $reader = New-Object System.IO.StreamReader($resp.GetResponseStream(), [Text.Encoding]::UTF8)
        $text = $reader.ReadToEnd()
        $reader.Dispose()
        $resp.Close()
    } catch [System.Net.WebException] {
        $errResp = $_.Exception.Response
        if (-not $errResp) { return [pscustomobject]@{ Status = 0; Text = $_.Exception.Message; Json = $null; TraceId = "" } }
        $status = [int]$errResp.StatusCode
        $respTrace = $errResp.Headers["X-Trace-Id"]
        $reader = New-Object System.IO.StreamReader($errResp.GetResponseStream(), [Text.Encoding]::UTF8)
        $text = $reader.ReadToEnd()
        $reader.Dispose()
        $errResp.Close()
    }
    $parsed = $null
    if ($text) { try { $parsed = $text | ConvertFrom-Json } catch { } }
    return [pscustomobject]@{ Status = $status; Text = $text; Json = $parsed; TraceId = $respTrace }
}

function Invoke-SseUtf8([string]$Uri, [hashtable]$Headers, [object]$BodyObj) {
    $json = $BodyObj | ConvertTo-Json -Depth 6 -Compress
    $bytes = [Text.Encoding]::UTF8.GetBytes($json)
    $req = [System.Net.HttpWebRequest]::Create($Uri)
    $req.Proxy = [System.Net.GlobalProxySelection]::GetEmptyWebProxy()
    $req.Method = "POST"
    $req.ContentType = "application/json; charset=utf-8"
    $req.Timeout = 90000
    $req.ReadWriteTimeout = 90000
    foreach ($k in $Headers.Keys) { $req.Headers.Add($k, [string]$Headers[$k]) }
    $req.ContentLength = $bytes.Length
    $s = $req.GetRequestStream()
    $s.Write($bytes, 0, $bytes.Length)
    $s.Close()

    try {
        $resp = $req.GetResponse()
    } catch [System.Net.WebException] {
        $errResp = $_.Exception.Response
        if (-not $errResp) { return [pscustomobject]@{ Status = 0; Body = $_.Exception.Message; Events = @(); Answer = "" } }
        $status = [int]$errResp.StatusCode
        $reader = New-Object System.IO.StreamReader($errResp.GetResponseStream(), [Text.Encoding]::UTF8)
        $text = $reader.ReadToEnd()
        $reader.Dispose()
        $errResp.Close()
        return [pscustomobject]@{ Status = $status; Body = $text; Events = @(); Answer = "" }
    }

    $reader = New-Object System.IO.StreamReader($resp.GetResponseStream(), [Text.Encoding]::UTF8)
    $raw = $reader.ReadToEnd()
    $reader.Dispose()
    $resp.Close()

    $normalized = $raw.Replace("`r`n", "`n")
    $events = New-Object System.Collections.Generic.List[object]
    foreach ($block in ($normalized -split "`n`n")) {
        if (-not $block.Trim()) { continue }
        $ev = "message"
        $lines = @()
        foreach ($line in ($block -split "`n")) {
            if ($line.StartsWith("event:")) { $ev = $line.Substring(6).Trim() }
            elseif ($line.StartsWith("data:")) { $lines += $line.Substring(5).TrimStart() }
        }
        if ($lines.Count -eq 0) { continue }
        $data = $null
        try { $data = ($lines -join "`n") | ConvertFrom-Json } catch { }
        if ($data) { $events.Add([pscustomobject]@{ event = $ev; data = $data }) }
    }
    return [pscustomobject]@{
        Status    = 200
        Events    = $events
        Answer    = (($events | Where-Object { $_.event -eq "delta" } | ForEach-Object { [string]$_.data.text }) -join "")
        Meta      = ($events | Where-Object { $_.event -eq "meta" } | Select-Object -First 1)
        ToolStart = @($events | Where-Object { $_.event -eq "tool_start" })
        ToolEnd   = @($events | Where-Object { $_.event -eq "tool_end" })
        Sources   = ($events | Where-Object { $_.event -eq "sources" } | Select-Object -First 1)
        Confirm   = ($events | Where-Object { $_.event -eq "need_confirm" } | Select-Object -First 1)
        Cards     = @($events | Where-Object { $_.event -eq "card" })
        Done      = ($events | Where-Object { $_.event -eq "done" } | Select-Object -First 1)
        Error     = ($events | Where-Object { $_.event -eq "error" } | Select-Object -First 1)
    }
}

Write-Host "============================================================" -ForegroundColor Cyan
Write-Host " M8-01 五分钟演示全链路演练（计划连续执行 $Repeat 轮）" -ForegroundColor Cyan
Write-Host " Java=$JavaBaseUrl | Agent=$AgentBaseUrl | Nginx=$NginxBaseUrl" -ForegroundColor Cyan
Write-Host "============================================================" -ForegroundColor Cyan

# 前置健康检查
$jh = Invoke-JsonUtf8 "GET" "$JavaBaseUrl/actuator/health"
$ah = Invoke-JsonUtf8 "GET" "$AgentBaseUrl/health"
if ($jh.Status -eq 200 -and $jh.Json.status -eq "UP") { Pass "前置检查：Java health=UP" } else { Fail "Java health 异常：$($jh.Status)" }
if ($ah.Status -eq 200) { Pass "前置检查：Python health=$($ah.Json.status) llmMode=$($ah.Json.llmMode)" } else { Fail "Python health 异常：$($ah.Status)" }

$chatPage = Invoke-JsonUtf8 "GET" "$NginxBaseUrl/chat.html"
if ($chatPage.Status -eq 200) { Pass "前置检查：Nginx 聊天页 /chat.html 可达 (200)" } else { Info "Nginx /chat.html 状态=$($chatPage.Status)（若使用备用端口可忽略 Nginx）" }

$roundFailures = 0
for ($round = 1; $round -le $Repeat; $round++) {
    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    $failBefore = $script:fail
    Write-Host ""
    Write-Host "-------------------- 第 $round / $Repeat 轮演示 --------------------" -ForegroundColor Yellow

    # 0) 一键数据重置
    $demoState = $null
    if (-not $SkipReset) {
        $resetLines = & powershell -NoProfile -ExecutionPolicy Bypass -File (Join-Path $Root "scripts\reset-demo.ps1") `
            -JavaBaseUrl $JavaBaseUrl -AgentBaseUrl $AgentBaseUrl -DemoPhone $DemoPhone -Quiet
        if ($LASTEXITCODE -ne 0) { Fail "第 $round 轮：reset-demo.ps1 执行失败"; $roundFailures++; continue }
        $jsonLine = @($resetLines | Where-Object { $_ -is [string] -and $_.StartsWith("DEMO_STATE_JSON=") }) | Select-Object -Last 1
        if ($jsonLine) { $demoState = $jsonLine.Substring("DEMO_STATE_JSON=".Length) | ConvertFrom-Json }
    }
    $normalVid = if ($demoState) { [long]$demoState.normalVoucherId } else { 1 }
    $seckillVid = if ($demoState) { [long]$demoState.seckillVoucherId } else { 0 }
    if ($seckillVid -le 0) {
        Fail "第 $round 轮：未能识别演示秒杀券 ID"
        $roundFailures++
        continue
    }
    Pass "R${round}-0 数据一键重置完成（normalVoucherId=$normalVid seckillVoucherId=$seckillVid ragPoints=$($demoState.ragPoints)）"

    # Step 1: 登录
    $codeResp = Invoke-JsonUtf8 "POST" "$JavaBaseUrl/user/code?phone=$DemoPhone"
    $code = (& $redisCli -h 127.0.0.1 -p 6379 GET "login:code:$DemoPhone" 2>&1 | Out-String).Trim()
    $loginResp = Invoke-JsonUtf8 "POST" "$JavaBaseUrl/user/login" @{} @{ phone = $DemoPhone; code = $code }
    if ($loginResp.Status -eq 200 -and $loginResp.Json.success -and $loginResp.Json.data.accessToken) {
        $token = $loginResp.Json.data.accessToken
        $userId = $loginResp.Json.data.userId
        $authHdr = @{ Authorization = "Bearer $token" }
        Pass "R${round}-1 登录成功（phone=$DemoPhone userId=$userId）"
    } else {
        Fail "R${round}-1 登录失败：$($loginResp.Text)"
        $roundFailures++
        continue
    }

    # Step 2: 推荐对话（工具状态 + 店铺卡片）
    $rec = Invoke-SseUtf8 "$JavaBaseUrl/agent/chat" $authHdr @{ message = "附近人均 120 以内的火锅" }
    $sid = if ($rec.Meta) { [string]$rec.Meta.data.sessionId } else { "" }
    $hasShopCard = @($rec.Cards | Where-Object { $_.data.cardType -eq "shop_list" }).Count -gt 0
    if ($rec.Status -eq 200 -and $sid -and $rec.ToolStart.Count -gt 0 -and $rec.ToolEnd.Count -gt 0 -and $hasShopCard -and $rec.Done) {
        $shopCount = @((@($rec.Cards | Where-Object { $_.data.cardType -eq "shop_list" })[0]).data.payload.items).Count
        Pass "R${round}-2 推荐对话成功（tools=$($rec.ToolStart.Count) shop_list=$shopCount 家 sessionId=$sid）"
    } else {
        Fail "R${round}-2 推荐对话异常（status=$($rec.Status) tools=$($rec.ToolStart.Count) shopCard=$hasShopCard answer=$($rec.Answer)）"
    }

    # Step 3: RAG 招牌菜与评价问答（sources + [n] 引用）
    $rag = Invoke-SseUtf8 "$JavaBaseUrl/agent/chat" $authHdr @{ sessionId = $sid; message = "103茶餐厅有什么招牌菜和评价？" }
    $srcItems = if ($rag.Sources -and $rag.Sources.data.items) { @($rag.Sources.data.items) } else { @() }
    $hasCitation = $rag.Answer -match '\[\d+\]'
    if ($rag.Status -eq 200 -and $srcItems.Count -gt 0 -and $hasCitation -and $rag.Done) {
        Pass "R${round}-3 RAG 评价问答成功（sources=$($srcItems.Count) 条，正文含 [n] 可追溯引用）"
    } else {
        Fail "R${round}-3 RAG 评价问答异常（status=$($rag.Status) sources=$($srcItems.Count) hasCitation=$hasCitation answer=$($rag.Answer)）"
    }

    # Step 4: 领券确认流（need_confirm -> resume approved=true -> voucher_result）
    $claimAsk = Invoke-SseUtf8 "$JavaBaseUrl/agent/chat" $authHdr @{ sessionId = $sid; message = "帮我领券 $normalVid" }
    if ($claimAsk.Status -eq 200 -and $claimAsk.Confirm) {
        $claimActId = [string]$claimAsk.Confirm.data.actionId
        $claimRes = Invoke-SseUtf8 "$JavaBaseUrl/agent/chat/resume" $authHdr @{ sessionId = $sid; actionId = $claimActId; approved = $true }
        $vCard = $claimRes.Cards | Where-Object { $_.data.cardType -eq "voucher_result" } | Select-Object -First 1
        if ($claimRes.Status -eq 200 -and $vCard -and $vCard.data.payload.ok -eq $true -and $claimRes.Done) {
            $claimTrace = if ($claimRes.Meta) { [string]$claimRes.Meta.data.traceId } else { "" }
            Pass "R${round}-4 领券确认流成功（actionId=$claimActId ok=true traceId=$claimTrace）"
        } else {
            Fail "R${round}-4 领券确认恢复异常（status=$($claimRes.Status) answer=$($claimRes.Answer)）"
        }
    } else {
        Fail "R${round}-4 领券未触发 need_confirm（status=$($claimAsk.Status) answer=$($claimAsk.Answer)）"
    }

    # Step 5: 秒杀排队流（need_confirm -> resume approved=true -> order_status -> 轮询 CREATED）
    $requestId = ""
    $orderId = ""
    $seckillTrace = ""
    $skAsk = Invoke-SseUtf8 "$JavaBaseUrl/agent/chat" $authHdr @{ sessionId = $sid; message = "帮我秒杀券 $seckillVid" }
    if ($skAsk.Status -eq 200 -and $skAsk.Confirm) {
        $skActId = [string]$skAsk.Confirm.data.actionId
        $skRes = Invoke-SseUtf8 "$JavaBaseUrl/agent/chat/resume" $authHdr @{ sessionId = $sid; actionId = $skActId; approved = $true }
        $oCard = $skRes.Cards | Where-Object { $_.data.cardType -eq "order_status" } | Select-Object -First 1
        if ($skRes.Status -eq 200 -and $oCard -and $oCard.data.payload.requestId) {
            $requestId = [string]$oCard.data.payload.requestId
            $seckillTrace = if ($skRes.Meta) { [string]$skRes.Meta.data.traceId } else { "" }
            # 轮询结果接口至 CREATED
            $finalStatus = ""
            for ($poll = 1; $poll -le 20; $poll++) {
                $rRes = Invoke-JsonUtf8 "GET" "$JavaBaseUrl/voucher-order/result/$requestId" $authHdr
                if ($rRes.Status -eq 200 -and $rRes.Json -and $rRes.Json.data) {
                    $finalStatus = [string]$rRes.Json.data.status
                    if ($finalStatus -eq "CREATED") {
                        $orderId = [string]$rRes.Json.data.orderId
                        break
                    }
                    if ($finalStatus -in @("FAILED", "CANCELLED")) { break }
                }
                Start-Sleep -Milliseconds 300
            }
            if ($finalStatus -eq "CREATED" -and $orderId) {
                Pass "R${round}-5 秒杀确认排队并落单成功（requestId=$requestId orderId=$orderId status=CREATED）"
            } else {
                Fail "R${round}-5 秒杀结果未收敛为 CREATED（requestId=$requestId finalStatus=$finalStatus）"
            }
        } else {
            Fail "R${round}-5 秒杀恢复未返回 order_status/requestId（status=$($skRes.Status) answer=$($skRes.Answer)）"
        }
    } else {
        Fail "R${round}-5 秒杀未触发 need_confirm（status=$($skAsk.Status) answer=$($skAsk.Answer)）"
    }

    # Step 6: 重复点击秒杀幂等 + 日志/审计核对 + 三方一致性核对
    if ($requestId) {
        $dupTrace = "m8-demo-r${round}-dup-$(Get-Date -Format 'HHmmss')"
        $dupHdr = @{ Authorization = "Bearer $token"; "X-Trace-Id" = $dupTrace }
        $dupResp = Invoke-JsonUtf8 "POST" "$JavaBaseUrl/voucher-order/seckill/$seckillVid" $dupHdr
        $dupReqId = if ($dupResp.Json -and $dupResp.Json.data) { [string]$dupResp.Json.data.requestId } else { "" }
        if ($dupReqId -eq $requestId) {
            Pass "R${round}-6a 重复点击秒杀幂等命中：返回同一 requestId=$dupReqId（HTTP $($dupResp.Status)）"
        } else {
            Fail "R${round}-6a 重复点击秒杀未返回同一 requestId（期望=$requestId 实际=$dupReqId status=$($dupResp.Status) text=$($dupResp.Text)）"
        }

        # 核对 Java 日志中同时存在该 requestId 或 traceId
        $javaLog = Join-Path $Root "target\logs\hmdp.log"
        if (Test-Path $javaLog) {
            $reqHits = @(Select-String -Path $javaLog -SimpleMatch $requestId -ErrorAction SilentlyContinue)
            $traceHits = if ($seckillTrace) { @(Select-String -Path $javaLog -SimpleMatch $seckillTrace -ErrorAction SilentlyContinue) } else { @() }
            if ($reqHits.Count -gt 0 -or $traceHits.Count -gt 0) {
                Pass "R${round}-6b 日志关联核对通过（requestId 命中 $($reqHits.Count) 行，traceId 命中 $($traceHits.Count) 行）"
            } else {
                Fail "R${round}-6b 日志中未检索到 requestId=$requestId 或 traceId=$seckillTrace"
            }
        }

        # 核对 MySQL/Redis/订单三方一致
        & powershell -NoProfile -ExecutionPolicy Bypass -File (Join-Path $Root "scripts\verify-seckill.ps1") -VoucherId $seckillVid | Out-Null
        if ($LASTEXITCODE -eq 0) {
            Pass "R${round}-6c 秒杀三方一致性核对通过（voucherId=$seckillVid）"
        } else {
            Fail "R${round}-6c 秒杀三方一致性核对失败（voucherId=$seckillVid）"
        }
    }

    $sw.Stop()
    if ($script:fail -gt $failBefore) {
        $roundFailures++
        Write-Host ("第 $round 轮耗时：{0:N1}s（存在失败项）" -f $sw.Elapsed.TotalSeconds) -ForegroundColor Red
    } else {
        Write-Host ("第 $round 轮耗时：{0:N1}s（全步绿灯）" -f $sw.Elapsed.TotalSeconds) -ForegroundColor Green
    }
}

Write-Host ""
Write-Host "============================================================" -ForegroundColor Cyan
Write-Host (" M8-01 演示演练汇总：轮次=$Repeat | 失败轮次=$roundFailures | PASS=$script:pass | FAIL=$script:fail") -ForegroundColor Cyan
Write-Host " 证据日志：$logPath" -ForegroundColor Cyan
Write-Host "============================================================" -ForegroundColor Cyan

Stop-Transcript | Out-Null
if ($script:fail -gt 0 -or $roundFailures -gt 0) { exit 1 }
exit 0
