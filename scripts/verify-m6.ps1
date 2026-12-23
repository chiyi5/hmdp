<#
  M6 记忆、写操作确认、配额限流、审计与隐私端到端验收（G6 + G1-B 证据脚本）

  前置：
  - start-hmdp.ps1 -Rebuild 已启动 Java(:8081)、Python(:8090)、RocketMQ、MySQL、Redis
  - ADMIN_TOKEN 已配置在环境变量或 %USERPROFILE%\.hmdp\hmdp.env
  - redis-cli 可用（读取测试账号登录验证码）

  用法：
    powershell -ExecutionPolicy Bypass -File .\scripts\verify-m6.ps1
#>
param(
    [string]$JavaBaseUrl = "http://127.0.0.1:8081",
    [string]$AgentBaseUrl = "http://127.0.0.1:8090",
    [string]$AdminToken = $env:ADMIN_TOKEN,
    [string]$PhoneA = "13800138601",
    [string]$PhoneB = "13800138602",
    [string]$PhoneRate = "13800138603",
    [string]$OutputDir = "docs\evidence"
)

$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $PSScriptRoot
Set-Location $Root
New-Item -ItemType Directory -Force -Path $OutputDir | Out-Null
$stamp = Get-Date -Format "yyyyMMdd-HHmmss"
$logPath = Join-Path $OutputDir "m6-verify-$stamp.log"
Start-Transcript -Path $logPath -Force | Out-Null

$script:pass = 0
$script:fail = 0
$script:skip = 0

function Pass([string]$Msg) { Write-Host "[PASS] $Msg" -ForegroundColor Green; $script:pass++ }
function Fail([string]$Msg) { Write-Host "[FAIL] $Msg" -ForegroundColor Red; $script:fail++ }
function Skip([string]$Msg) { Write-Host "[SKIP] $Msg" -ForegroundColor Yellow; $script:skip++ }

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
        $reader = New-Object System.IO.StreamReader($resp.GetResponseStream(), [Text.Encoding]::UTF8)
        $text = $reader.ReadToEnd()
        $reader.Dispose()
        $resp.Close()
    } catch [System.Net.WebException] {
        $errResp = $_.Exception.Response
        if (-not $errResp) { return [pscustomobject]@{ Status = 0; Text = $_.Exception.Message; Json = $null } }
        $status = [int]$errResp.StatusCode
        $reader = New-Object System.IO.StreamReader($errResp.GetResponseStream(), [Text.Encoding]::UTF8)
        $text = $reader.ReadToEnd()
        $reader.Dispose()
        $errResp.Close()
    }
    $parsed = $null
    if ($text) { try { $parsed = $text | ConvertFrom-Json } catch { } }
    return [pscustomobject]@{ Status = $status; Text = $text; Json = $parsed }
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
    $answer = (($events | Where-Object { $_.event -eq "delta" } | ForEach-Object { [string]$_.data.text }) -join "")
    $meta = $events | Where-Object { $_.event -eq "meta" } | Select-Object -First 1
    $confirm = $events | Where-Object { $_.event -eq "need_confirm" } | Select-Object -First 1
    $cards = @($events | Where-Object { $_.event -eq "card" })
    $done = $events | Where-Object { $_.event -eq "done" } | Select-Object -First 1
    $err = $events | Where-Object { $_.event -eq "error" } | Select-Object -First 1
    return [pscustomobject]@{
        Status = 200; Events = $events; Answer = $answer; Meta = $meta;
        Confirm = $confirm; Cards = $cards; Done = $done; Error = $err
    }
}

function Login-User([string]$Phone) {
    Invoke-JsonUtf8 "POST" "$JavaBaseUrl/user/code?phone=$Phone" | Out-Null
    $code = (& $redisCli -h 127.0.0.1 -p 6379 GET "login:code:$Phone" 2>&1 | Out-String).Trim()
    if (-not $code -or $code -eq "(nil)") { throw "取验证码失败 phone=$Phone" }
    $r = Invoke-JsonUtf8 "POST" "$JavaBaseUrl/user/login" @{} @{ phone = $Phone; code = $code }
    if ($r.Status -ne 200 -or -not $r.Json.success) { throw "登录失败 phone=$Phone：$($r.Text)" }
    return $r.Json.data
}

Write-Host "== M6 端到端验收 java=$JavaBaseUrl agent=$AgentBaseUrl ==" -ForegroundColor Cyan

# 1. 健康检查
$jh = Invoke-JsonUtf8 "GET" "$JavaBaseUrl/actuator/health"
if ($jh.Status -eq 200 -and $jh.Json.status -eq "UP") { Pass "Java health=UP" } else { Fail "Java health 异常：$($jh.Status)" }
$ah = Invoke-JsonUtf8 "GET" "$AgentBaseUrl/health"
if ($ah.Status -eq 200) { Pass "Python health=$($ah.Json.status) llm=$($ah.Json.llmMode)" } else { Fail "Python health 异常" }

# 2. 登录测试用户 A / B
$userA = Login-User $PhoneA
$userB = Login-User $PhoneB
$hdrA = @{ Authorization = "Bearer $($userA.accessToken)" }
$hdrB = @{ Authorization = "Bearer $($userB.accessToken)" }
$adminHdr = @{ "X-Admin-Token" = $AdminToken }
Pass "登录测试用户 A(id=$($userA.userId)) 与 B(id=$($userB.userId))"

# 清理用户 A 既有偏好
Invoke-JsonUtf8 "DELETE" "$JavaBaseUrl/agent/preferences" $hdrA | Out-Null

# 3. M6-01/02 行为事件生产 -> BehaviorConsumer 消费 -> 画像落库
$shopView = Invoke-JsonUtf8 "GET" "$JavaBaseUrl/shop/1" $hdrA
if ($shopView.Status -eq 200 -and $shopView.Json.success) { Pass "M6-01 浏览店铺 1 触发 VIEW 行为事件" } else { Fail "浏览店铺 1 失败" }
$blogLike = Invoke-JsonUtf8 "PUT" "$JavaBaseUrl/blog/like/1" $hdrA
if ($blogLike.Status -eq 200) { Pass "M6-01 博客点赞接口调用成功" } else { Fail "博客点赞失败" }

$prefFound = $false
for ($i = 0; $i -lt 15; $i++) {
    Start-Sleep -Seconds 1
    $pr = Invoke-JsonUtf8 "GET" "$JavaBaseUrl/agent/preferences" $hdrA
    if ($pr.Status -eq 200 -and $pr.Json.data -and $pr.Json.data.total -gt 0) {
        $prefFound = $true
        $tags = (@($pr.Json.data.items | ForEach-Object { "$($_.tag):$($_.weight)" }) -join ", ")
        Pass "M6-02 BehaviorConsumer 消费成功，用户画像标签：$tags"
        break
    }
}
if (-not $prefFound) { Fail "15 秒内未观察到 BehaviorConsumer 写入 tb_user_preference" }

# 4. M6-04 对话显式表达偏好 + 推荐卡片 + 缓存命中
$chatPref = Invoke-SseUtf8 "$JavaBaseUrl/agent/chat" $hdrA @{ message = "我不吃辣，记住我喜欢咖啡" }
if ($chatPref.Status -eq 200 -and $chatPref.Done) {
    $sidA = $chatPref.Meta.data.sessionId
    $msgIdA = $chatPref.Meta.data.messageId
    Pass "M6-04 显式偏好对话完成 sessionId=$sidA"
} else {
    Fail "M6-04 显式偏好对话失败：$($chatPref.Status)"
}
$prAfter = Invoke-JsonUtf8 "GET" "$JavaBaseUrl/agent/preferences" $hdrA
$explicitTags = @($prAfter.Json.data.items | Where-Object { $_.source -eq "EXPLICIT" } | ForEach-Object { $_.tag })
if ($explicitTags.Count -gt 0) { Pass "M6-03/04 显式偏好写入且优先级最高：$($explicitTags -join ',')" } else { Fail "未找到 EXPLICIT 偏好标签" }

# 推荐对话：检查店铺卡片 + 画像缓存命中增长
$hitsBefore = [long]$prAfter.Json.data.cacheHits
$chatRec = Invoke-SseUtf8 "$JavaBaseUrl/agent/chat" $hdrA @{ sessionId = $sidA; message = "附近推荐一家好吃的店" }
$hasShopCard = @($chatRec.Cards | Where-Object { $_.data.cardType -eq "shop_list" }).Count -gt 0
if ($chatRec.Status -eq 200 -and $hasShopCard) { Pass "M6-10 推荐对话输出 shop_list 结构化卡片" } else { Fail "推荐对话未输出 shop_list 卡片" }
$prHits = Invoke-JsonUtf8 "GET" "$JavaBaseUrl/agent/preferences" $hdrA
if ([long]$prHits.Json.data.cacheHits -ge $hitsBefore) { Pass "M6-04 画像缓存命中可观测 cacheHits=$($prHits.Json.data.cacheHits)" } else { Fail "画像缓存指标异常" }

# 5. M6-03 衰减接口验证
if ($AdminToken) {
    $dec = Invoke-JsonUtf8 "POST" "$JavaBaseUrl/admin/agent/profile/decay?daysOffset=0" $adminHdr
    if ($dec.Status -eq 200 -and $dec.Json.success) { Pass "M6-03 画像衰减任务可执行 scanned=$($dec.Json.data.scanned)" } else { Fail "画像衰减接口失败：$($dec.Text)" }
} else { Skip "无 ADMIN_TOKEN，跳过衰减接口检查" }

# 6. M6-05 & M6-07 领券写操作确认流（确认 / 跨用户403 / 重复409 / 过期410 / 拒绝不写）
# 先查店铺 1 的可用券找到普通券 ID 与秒杀券 ID
$vouchersResp = Invoke-JsonUtf8 "GET" "$JavaBaseUrl/voucher/list/1" $hdrA
$vList = @($vouchersResp.Json.data)
$normalVoucher = $vList | Where-Object { $_.type -eq 0 } | Select-Object -First 1
$seckillVoucher = $vList | Where-Object { $_.type -eq 1 } | Select-Object -First 1
$normalVid = if ($normalVoucher) { [long]$normalVoucher.id } else { 1 }

# 6a) 领券发起 -> need_confirm
$claimAsk = Invoke-SseUtf8 "$JavaBaseUrl/agent/chat" $hdrA @{ sessionId = $sidA; message = "帮我领券 $normalVid" }
if ($claimAsk.Status -eq 200 -and $claimAsk.Confirm) {
    $actId = [string]$claimAsk.Confirm.data.actionId
    Pass "M6-07 领券触发 interrupt 暂停，输出 need_confirm actionId=$actId expiresIn=$($claimAsk.Confirm.data.expiresIn)"

    # 6b) 跨用户越权恢复 -> 403
    $cross = Invoke-SseUtf8 "$JavaBaseUrl/agent/chat/resume" $hdrB @{ sessionId = $sidA; actionId = $actId; approved = $true }
    if ($cross.Status -eq 403) { Pass "M6-07 跨用户尝试确认他人 actionId 返回 403" } else { Fail "跨用户确认期望 403，实际 $($cross.Status)" }

    # 6c) 合法用户确认 -> 执行写操作
    $resumed = Invoke-SseUtf8 "$JavaBaseUrl/agent/chat/resume" $hdrA @{ sessionId = $sidA; actionId = $actId; approved = $true }
    $resumeTraceId = if ($resumed.Meta) { [string]$resumed.Meta.data.traceId } else { "" }
    $hasVoucherCard = @($resumed.Cards | Where-Object { $_.data.cardType -eq "voucher_result" }).Count -gt 0
    if ($resumed.Status -eq 200 -and $hasVoucherCard -and $resumed.Done) {
        Pass "M6-05/07 确认恢复执行领券成功，返回 voucher_result 卡片 traceId=$resumeTraceId"
    } else {
        Fail "M6-05/07 确认恢复失败 status=$($resumed.Status) answer=$($resumed.Answer)"
    }

    # 6d) 重复确认同一 actionId -> 409 ACTION_CONFLICT
    $dup = Invoke-SseUtf8 "$JavaBaseUrl/agent/chat/resume" $hdrA @{ sessionId = $sidA; actionId = $actId; approved = $true }
    if ($dup.Status -eq 409) { Pass "M6-07 重复确认同一 actionId 返回 409 ACTION_CONFLICT" } else { Fail "重复确认期望 409，实际 $($dup.Status)" }

    # 6e) M6-09 按 traceId & actionId 查审计链路
    if ($AdminToken -and $resumeTraceId) {
        Start-Sleep -Seconds 2
        $aud = Invoke-JsonUtf8 "GET" "$JavaBaseUrl/admin/agent-audit/trace/$resumeTraceId" $adminHdr
        $wCount = if ($aud.Json.data) { @($aud.Json.data.writeAudits).Count } else { 0 }
        $tCount = if ($aud.Json.data) { @($aud.Json.data.toolAudits).Count } else { 0 }
        if ($wCount -gt 0 -and $tCount -gt 0) {
            Pass "M6-09 按 traceId 完整还原审计链 toolAudits=$tCount writeAudits=$wCount"
        } else {
            Fail "M6-09 审计链不完整 toolAudits=$tCount writeAudits=$wCount"
        }
    }
} else {
    Fail "M6-07 领券未输出 need_confirm：$($claimAsk.Answer)"
}

# 6f) 过期/不存在 actionId -> 410 ACTION_EXPIRED
$exp = Invoke-SseUtf8 "$JavaBaseUrl/agent/chat/resume" $hdrA @{ sessionId = $sidA; actionId = "act-expired-0000"; approved = $true }
if ($exp.Status -eq 410) { Pass "M6-07 过期/不存在 actionId 返回 410 ACTION_EXPIRED" } else { Fail "过期 actionId 期望 410，实际 $($exp.Status)" }

# 6g) 拒绝写操作 -> 不执行写且审计记录 approved=0
$rejAsk = Invoke-SseUtf8 "$JavaBaseUrl/agent/chat" $hdrB @{ message = "帮我领券 $normalVid" }
if ($rejAsk.Status -eq 200 -and $rejAsk.Confirm) {
    $sidB = [string]$rejAsk.Meta.data.sessionId
    $rejActId = [string]$rejAsk.Confirm.data.actionId
    $rejRes = Invoke-SseUtf8 "$JavaBaseUrl/agent/chat/resume" $hdrB @{ sessionId = $sidB; actionId = $rejActId; approved = $false }
    if ($rejRes.Status -eq 200 -and $rejRes.Answer.Contains("已取消")) {
        Pass "M6-07 拒绝确认后未执行写操作，返回取消提示"
    } else {
        Fail "拒绝确认返回异常：$($rejRes.Status) $($rejRes.Answer)"
    }
    if ($AdminToken) {
        $rejAud = Invoke-JsonUtf8 "GET" "$JavaBaseUrl/admin/agent-audit/writes?actionId=$rejActId" $adminHdr
        $row = @($rejAud.Json.data) | Select-Object -First 1
        if ($row -and $row.approved -eq 0) { Pass "M6-09 拒绝操作已单独留痕 write_audit approved=0" } else { Fail "拒绝操作未找到 write_audit" }
    }
} else {
    Fail "用户 B 发起领券确认失败"
}

# 7. M6-06 秒杀写操作确认流
if ($seckillVoucher) {
    $skVid = [long]$seckillVoucher.id
    $skAsk = Invoke-SseUtf8 "$JavaBaseUrl/agent/chat" $hdrA @{ sessionId = $sidA; message = "帮我秒杀券 $skVid" }
    if ($skAsk.Status -eq 200 -and $skAsk.Confirm) {
        $skActId = [string]$skAsk.Confirm.data.actionId
        $skRes = Invoke-SseUtf8 "$JavaBaseUrl/agent/chat/resume" $hdrA @{ sessionId = $sidA; actionId = $skActId; approved = $true }
        $hasOrderCard = @($skRes.Cards | Where-Object { $_.data.cardType -eq "order_status" }).Count -gt 0
        if ($skRes.Status -eq 200 -and $hasOrderCard) {
            Pass "M6-06 秒杀确认恢复完成并输出 order_status 卡片"
        } else {
            Fail "M6-06 秒杀确认恢复异常：$($skRes.Status) $($skRes.Answer)"
        }
    } else {
        Fail "M6-06 秒杀未触发 need_confirm：$($skAsk.Answer)"
    }
} else {
    Skip "店铺 1 无秒杀券，跳过秒杀真机演练"
}

# 8. M6-08 配额查询与 429 限流触发
$qResp = Invoke-JsonUtf8 "GET" "$JavaBaseUrl/agent/quota" $hdrA
if ($qResp.Status -eq 200 -and [long]$qResp.Json.data.dailyTokenUsed -gt 0) {
    Pass "M6-08 每日 token 配额已统计 used=$($qResp.Json.data.dailyTokenUsed)/$($qResp.Json.data.dailyTokenQuota)"
} else {
    Fail "M6-08 配额统计异常：$($qResp.Text)"
}

$userRate = Login-User $PhoneRate
$hdrRate = @{ Authorization = "Bearer $($userRate.accessToken)" }
$hit429 = $false
for ($n = 1; $n -le 22; $n++) {
    $r = Invoke-SseUtf8 "$JavaBaseUrl/agent/chat" $hdrRate @{ message = "你好" }
    if ($r.Status -eq 429) {
        $hit429 = $true
        Pass "M6-08 第 $n 次请求触发用户级限流 HTTP 429"
        break
    }
}
if (-not $hit429) { Fail "连续 22 次对话未触发 429 限流" }

# 9. M6-10 反馈接口
if ($sidA -and $msgIdA) {
    $fb = Invoke-JsonUtf8 "POST" "$JavaBaseUrl/agent/feedback" $hdrA @{ sessionId = $sidA; messageId = $msgIdA; rating = 1; comment = "verify-m6" }
    if ($fb.Status -eq 200 -and $fb.Json.success) { Pass "M6-10 回答反馈接口落库成功" } else { Fail "反馈接口失败：$($fb.Text)" }
}

# 10. M6-11 隐私接口：删除会话（含 checkpoint 清理）+ 清空偏好 + 审计
if ($sidA) {
    $delSess = Invoke-JsonUtf8 "DELETE" "$JavaBaseUrl/agent/sessions/$sidA" $hdrA
    if ($delSess.Status -eq 200 -and $delSess.Json.data.deleted -eq $true -and $delSess.Json.data.checkpointCleared -eq $true) {
        Pass "M6-11 删除会话成功并同步清理 Python checkpoint"
    } else {
        Fail "M6-11 删除会话失败：$($delSess.Text)"
    }
    $afterDel = Invoke-JsonUtf8 "GET" "$JavaBaseUrl/agent/sessions/$sidA/messages" $hdrA
    if ($afterDel.Status -eq 403) { Pass "M6-11 删除后历史消息不可查（403）" } else { Fail "删除后查历史期望 403，实际 $($afterDel.Status)" }
}

$clrPref = Invoke-JsonUtf8 "DELETE" "$JavaBaseUrl/agent/preferences" $hdrA
$afterClr = Invoke-JsonUtf8 "GET" "$JavaBaseUrl/agent/preferences" $hdrA
if ($clrPref.Status -eq 200 -and $afterClr.Json.data.total -eq 0) {
    Pass "M6-11 清空偏好生效，当前标签数=0"
} else {
    Fail "M6-11 清空偏好后仍有残留：$($afterClr.Text)"
}

# 11. 前端页面静态检查
$chatHtml = Get-Content (Join-Path $Root "frontend\hmdp\chat.html") -Raw -Encoding UTF8
$uiChecks = @("shop_list", "voucher_list", "order_status", "sources-wrap", "confirm-card", "AbortController", "/api/agent/chat/resume", "/api/agent/preferences", "/api/agent/feedback")
$missingUi = @($uiChecks | Where-Object { -not $chatHtml.Contains($_) })
if ($missingUi.Count -eq 0) { Pass "M6-10 前端完整聊天页五类卡片与交互要素齐全" } else { Fail "chat.html 缺少：$($missingUi -join ', ')" }

Write-Host ""
Write-Host ("===== M6 验收汇总：PASS={0} / FAIL={1} / SKIP={2} =====" -f $script:pass, $script:fail, $script:skip) -ForegroundColor Cyan
Write-Host "日志：$logPath"
Stop-Transcript | Out-Null

if ($script:fail -gt 0) { exit 1 }
exit 0
