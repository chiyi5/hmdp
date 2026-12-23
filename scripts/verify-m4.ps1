<#
  M4 端到端验证（G4 证据脚本）

  覆盖：
  1. 未登录访问 /api/agent/chat → 401
  2. 正常对话：meta / tool_start / tool_end / delta / done，回答非空
  3. 会话历史：user + assistant 消息可查
  4. 跨用户访问会话 → 403
  5. 越界问题不调用工具
  6. 聊天页可访问（/chat.html）
  7. 当前 LLM 模式与配置一致（-ExpectLlmMode）

  前置：
  - start-hmdp.ps1 -Rebuild 已启动 Java/Python/Nginx
  - 本机 redis-cli 可用（读登录验证码）
  - 已执行 scripts/apply-m4-nginx.ps1（SSE 不缓冲、chat.html 已复制）

  用法：
    powershell -ExecutionPolicy Bypass -File .\scripts\verify-m4.ps1
    powershell -ExecutionPolicy Bypass -File .\scripts\verify-m4.ps1 -ExpectLlmMode mock
#>
param(
    [string]$ApiBaseUrl = "http://127.0.0.1:8080",
    [string]$PhoneA = "13800138201",
    [string]$PhoneB = "13800138202",
    [string]$ExpectLlmMode = ""
)

$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $PSScriptRoot
Set-Location $Root
$script:pass = 0
$script:fail = 0

function Pass([string]$Message) { Write-Host "[PASS] $Message" -ForegroundColor Green; $script:pass++ }
function Fail([string]$Message) { Write-Host "[FAIL] $Message" -ForegroundColor Red; $script:fail++ }
function Assert-Equal($Actual, $Expected, [string]$Name) {
    if ($Actual -eq $Expected) { Pass "$Name（$Actual）" }
    else { Fail "$Name：期望 $Expected，实际 $Actual" }
}
function Assert-Contains([string]$Text, [string]$Needle, [string]$Name) {
    if ($Text -and $Text.Contains($Needle)) { Pass $Name }
    else { Fail "$Name：未找到“$Needle”" }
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
if (-not $redisCli) { throw "未找到 redis-cli：需要读取登录验证码" }

function Login([string]$Phone) {
    Invoke-RestMethod -Uri "$ApiBaseUrl/api/user/code?phone=$Phone" -Method Post -TimeoutSec 10 | Out-Null
    $code = (& $redisCli -h 127.0.0.1 -p 6379 GET "login:code:$Phone" 2>&1 | Out-String).Trim()
    if (-not $code -or $code -eq "(nil)") { throw "取验证码失败 phone=$Phone" }
    $body = @{ phone = $Phone; code = $code } | ConvertTo-Json
    $login = Invoke-RestMethod -Uri "$ApiBaseUrl/api/user/login" -Method Post `
        -ContentType "application/json" -Body $body -TimeoutSec 10
    if (-not $login.success) { throw "登录失败 phone=$Phone：$($login.errorMsg)" }
    return $login.data
}

function Read-Sse([System.Net.WebResponse]$Response) {
    $reader = New-Object System.IO.StreamReader($Response.GetResponseStream(), [Text.Encoding]::UTF8)
    $buffer = ""
    $events = New-Object System.Collections.Generic.List[object]
    while (-not $reader.EndOfStream) {
        $chunk = New-Object char[] 1024
        $read = $reader.Read($chunk, 0, $chunk.Length)
        if ($read -le 0) { break }
        $buffer += (-join $chunk[0..($read - 1)])
        $buffer = $buffer.Replace("`r`n", "`n")
        while ($buffer.Contains("`n`n")) {
            $idx = $buffer.IndexOf("`n`n")
            $block = $buffer.Substring(0, $idx)
            $buffer = $buffer.Substring($idx + 2)
            $event = "message"
            $dataLines = @()
            foreach ($line in ($block -split "`r?`n")) {
                if ($line.StartsWith("event:")) { $event = $line.Substring(6).Trim() }
                elseif ($line.StartsWith("data:")) { $dataLines += $line.Substring(5).TrimStart() }
            }
            if ($dataLines.Count -eq 0) { continue }
            $json = $null
            try { $json = ($dataLines -join "`n") | ConvertFrom-Json } catch { }
            if ($json) { $events.Add([pscustomobject]@{ event = $event; data = $json }) }
        }
    }
    $reader.Dispose()
    $answer = (($events | Where-Object { $_.event -eq "delta" } | ForEach-Object { [string]$_.data.text }) -join "")
    $meta = $events | Where-Object { $_.event -eq "meta" } | Select-Object -First 1
    $done = $events | Where-Object { $_.event -eq "done" } | Select-Object -First 1
    $error = $events | Where-Object { $_.event -eq "error" } | Select-Object -First 1
    return [pscustomobject]@{ Events = $events; Answer = $answer; Meta = $meta; Done = $done; Error = $error }
}

function Chat([string]$Token, [string]$Message, [string]$SessionId = $null) {
    $payload = @{ message = $Message } | ConvertTo-Json
    if ($SessionId) { $payload = @{ message = $Message; sessionId = $SessionId } | ConvertTo-Json }
    $bytes = [Text.Encoding]::UTF8.GetBytes($payload)

    $request = [System.Net.HttpWebRequest]::Create("$ApiBaseUrl/api/agent/chat")
    $request.Method = "POST"
    $request.ContentType = "application/json"
    $request.Headers.Add("Authorization", "Bearer $Token")
    $request.Timeout = 90000
    $request.ReadWriteTimeout = 90000
    $request.ContentLength = $bytes.Length
    $stream = $request.GetRequestStream()
    $stream.Write($bytes, 0, $bytes.Length)
    $stream.Close()

    try {
        $response = $request.GetResponse()
    } catch [System.Net.WebException] {
        $errorResponse = $_.Exception.Response
        if (-not $errorResponse) {
            return [pscustomobject]@{ Status = 0; Body = $_.Exception.Message; Events = @(); Answer = "" }
        }
        $reader = New-Object System.IO.StreamReader($errorResponse.GetResponseStream(), [Text.Encoding]::UTF8)
        $text = $reader.ReadToEnd()
        $reader.Dispose()
        $status = [int]$errorResponse.StatusCode
        $errorResponse.Close()
        return [pscustomobject]@{ Status = $status; Body = $text; Events = @(); Answer = "" }
    }

    $sse = Read-Sse $response
    $response.Close()
    $sse | Add-Member -NotePropertyName Status -NotePropertyValue 200 -Force
    return $sse
}

Write-Host "== M4 端到端验证 api=$ApiBaseUrl ==" -ForegroundColor Cyan

# 0) 当前模式
try {
    $health = Invoke-RestMethod -Uri "http://127.0.0.1:8090/health" -TimeoutSec 5
    Write-Host "   Agent /health：llmMode=$($health.llmMode) status=$($health.status)"
} catch { Fail "Agent 健康检查失败：$($_.Exception.Message)" }
if ($ExpectLlmMode -and $health) {
    Assert-Equal $health.llmMode $ExpectLlmMode "LLM 模式"
}

$userA = Login $PhoneA
Pass "登录用户 A userId=$($userA.userId)"
$userB = Login $PhoneB
Pass "登录用户 B userId=$($userB.userId)"

# 1) 未登录
try {
    Invoke-WebRequest -Uri "$ApiBaseUrl/api/agent/chat" -Method Post -ContentType "application/json" `
        -Body (@{ message = "你好" } | ConvertTo-Json) -UseBasicParsing -TimeoutSec 10 | Out-Null
    Fail "未登录访问未被拒绝"
} catch {
    $status = [int]$_.Exception.Response.StatusCode
    Assert-Equal $status 401 "未登录访问被拒绝"
}

# 2) 正常对话
$chat = Chat $userA.accessToken "附近人均 100 以内的火锅"
Assert-Equal $chat.Status 200 "对话返回 200"
if ($chat.Error) {
    Write-Host "   [INFO] SSE error：code=$($chat.Error.data.code) message=$($chat.Error.data.message)" -ForegroundColor Yellow
}
$eventNames = @($chat.Events | ForEach-Object { $_.event })
if ($eventNames -contains "meta") { Pass "收到 meta" } else { Fail "缺少 meta" }
if ($eventNames -contains "tool_start" -and $eventNames -contains "tool_end") { Pass "收到工具事件" } else { Fail "缺少工具事件" }
if ($eventNames -contains "delta" -and $chat.Answer.Trim().Length -gt 0) { Pass "收到流式回答（$($chat.Answer.Length) 字）" } else { Fail "回答为空" }
if ($chat.Done) { Pass "收到 done（finishReason=$($chat.Done.data.finishReason)）" } else { Fail "缺少 done" }
$sessionId = if ($chat.Meta) { $chat.Meta.data.sessionId } else { $null }
if ($sessionId) { Pass "会话 sessionId=$sessionId" } else { Fail "缺少 sessionId" }

# 3) 历史
if ($sessionId) {
    try {
        $history = Invoke-RestMethod -Uri "$ApiBaseUrl/api/agent/sessions/$sessionId/messages?limit=100" `
            -Headers @{ Authorization = "Bearer $($userA.accessToken)" } -TimeoutSec 10
        $roles = @($history.data | ForEach-Object { $_.role })
        if ($roles -contains "user" -and $roles -contains "assistant") { Pass "历史包含 user + assistant（$($roles.Count) 条）" }
        else { Fail "历史消息不完整：$($roles -join ',')" }
        $assistant = $history.data | Where-Object { $_.role -eq "assistant" } | Select-Object -First 1
        if ($assistant -and $assistant.content.Length -gt 0) { Pass "助手回答已落库" } else { Fail "助手回答未落库" }
    } catch { Fail "查询历史失败：$($_.Exception.Message)" }

    # 4) 跨用户
    try {
        Invoke-RestMethod -Uri "$ApiBaseUrl/api/agent/sessions/$sessionId/messages" `
            -Headers @{ Authorization = "Bearer $($userB.accessToken)" } -TimeoutSec 10 | Out-Null
        Fail "用户 B 访问用户 A 的会话未被拒绝"
    } catch {
        Assert-Equal ([int]$_.Exception.Response.StatusCode) 403 "跨用户访问会话被拒绝"
    }
}

# 5) 越界问题
$oos = Chat $userA.accessToken "今天天气怎么样"
$oosNames = @($oos.Events | ForEach-Object { $_.event })
if ($oosNames -notcontains "tool_start") { Pass "越界问题未调用工具" } else { Fail "越界问题触发了工具" }
Assert-Contains $oos.Answer "不在我能处理" "越界问题给出边界回答"

# 6) 聊天页
try {
    $page = Invoke-WebRequest -Uri "$ApiBaseUrl/chat.html" -UseBasicParsing -TimeoutSec 10
    Assert-Equal ([int]$page.StatusCode) 200 "聊天页可访问"
    Assert-Contains $page.Content 'id="messages"' "聊天页包含消息容器"
} catch { Fail "聊天页不可访问：$($_.Exception.Message)" }

Write-Host ""
Write-Host "== 结果：PASS=$script:pass FAIL=$script:fail ==" -ForegroundColor Cyan
if ($script:fail -gt 0) { exit 1 }
exit 0
