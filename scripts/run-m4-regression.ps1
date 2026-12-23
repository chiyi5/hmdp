<#
  M4-16 对话回归脚本
  读取问题集 JSON，逐条调用 /api/agent/chat（SSE），记录工具轨迹、首字延迟、总耗时与回答。
  问题集格式见 loadtest\m4-questions.example.json；正式 20 条由用户提供后放到
  loadtest\m4-questions.json（或 -QuestionsFile 指定）。

  用法：
    powershell -ExecutionPolicy Bypass -File .\scripts\run-m4-regression.ps1
    powershell -ExecutionPolicy Bypass -File .\scripts\run-m4-regression.ps1 -QuestionsFile loadtest\m4-questions.json
#>
param(
    [string]$ApiBaseUrl = "http://127.0.0.1:8080",
    [string]$Phone = "13800138201",
    [string]$QuestionsFile = "loadtest\m4-questions.json",
    [string]$OutFile = ""
)

$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $PSScriptRoot
Set-Location $Root

if (-not (Test-Path $QuestionsFile)) {
    throw "缺少问题集：$QuestionsFile。可先复制 loadtest\m4-questions.example.json，或等用户提供 20 条后重跑"
}
if (-not $OutFile) {
    $OutFile = "docs\evidence\m4-regression-" + (Get-Date -Format "yyyyMMdd-HHmmss") + ".json"
}
New-Item -ItemType Directory -Force -Path (Split-Path $OutFile) | Out-Null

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

Invoke-RestMethod -Uri "$ApiBaseUrl/api/user/code?phone=$Phone" -Method Post -TimeoutSec 10 | Out-Null
$code = (& $redisCli -h 127.0.0.1 -p 6379 GET "login:code:$Phone" 2>&1 | Out-String).Trim()
if (-not $code -or $code -eq "(nil)") { throw "取验证码失败 phone=$Phone" }
$login = Invoke-RestMethod -Uri "$ApiBaseUrl/api/user/login" -Method Post -ContentType "application/json" `
    -Body (@{ phone = $Phone; code = $code } | ConvertTo-Json) -TimeoutSec 10
if (-not $login.success) { throw "登录失败：$($login.errorMsg)" }
$token = $login.data.accessToken
$userId = $login.data.userId

$questionsPath = (Resolve-Path $QuestionsFile).Path
try {
    $questionsText = [System.IO.File]::ReadAllText($questionsPath, [Text.Encoding]::UTF8)
    $questions = $questionsText | ConvertFrom-Json
}
catch {
    # 兜底：极少数文件是 ANSI 编码；UTF-8 解析失败后再按系统默认读取
    $questionsText = [System.IO.File]::ReadAllText($questionsPath, [Text.Encoding]::Default)
    $questions = $questionsText | ConvertFrom-Json
}
if ($questions -isnot [System.Array]) { $questions = @($questions) }
Write-Host "== M4 回归：$($questions.Count) 条问题，用户 $userId ==" -ForegroundColor Cyan

$results = New-Object System.Collections.Generic.List[object]

function Read-Sse([System.Net.WebResponse]$Response, [System.Diagnostics.Stopwatch]$Watch) {
    $reader = New-Object System.IO.StreamReader($Response.GetResponseStream(), [Text.Encoding]::UTF8)
    $buffer = ""
    $events = New-Object System.Collections.Generic.List[object]
    $firstDeltaMs = $null
    $answer = ""
    $sessionId = $null
    $messageId = $null
    while (-not $reader.EndOfStream) {
        $chunk = New-Object char[] 1024
        $read = $reader.Read($chunk, 0, $chunk.Length)
        if ($read -le 0) { break }
        $buffer += (-join $chunk[0..($read - 1)])
        $buffer = $buffer.Replace("`r`n", "`n")
        if ($null -eq $firstDeltaMs -and ($buffer -match 'event:\s*delta')) {
            $firstDeltaMs = [int]$Watch.ElapsedMilliseconds
        }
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
            if (-not $json) { continue }
            $events.Add([pscustomobject]@{ event = $event; data = $json })
            if ($event -eq "meta") { $sessionId = $json.sessionId; $messageId = $json.messageId }
            if ($event -eq "delta") { $answer += [string]$json.text }
            if ($event -eq "error") { $answer += "`n[error] " + $json.message }
        }
    }
    $reader.Dispose()
    return [pscustomobject]@{
        Events = $events
        Answer = $answer
        SessionId = $sessionId
        MessageId = $messageId
        FirstDeltaMs = $firstDeltaMs
    }
}

$index = 0
foreach ($q in $questions) {
    $index++
    $watch = [System.Diagnostics.Stopwatch]::StartNew()
    $payload = @{ message = [string]$q.question } | ConvertTo-Json -Depth 5
    $bytes = [Text.Encoding]::UTF8.GetBytes($payload)
    $request = [System.Net.HttpWebRequest]::Create("$ApiBaseUrl/api/agent/chat")
    $request.Method = "POST"
    $request.ContentType = "application/json"
    $request.Headers.Add("Authorization", "Bearer $token")
    $request.Timeout = 60000
    $request.ReadWriteTimeout = 60000
    $request.ContentLength = $bytes.Length
    $stream = $request.GetRequestStream()
    $stream.Write($bytes, 0, $bytes.Length)
    $stream.Close()
    try {
        try {
            $response = $request.GetResponse()
        } catch [System.Net.WebException] {
            $errorResponse = $_.Exception.Response
            if (-not $errorResponse) { throw }
            $reader = New-Object System.IO.StreamReader($errorResponse.GetResponseStream(), [Text.Encoding]::UTF8)
            $errorText = $reader.ReadToEnd()
            $reader.Dispose()
            $statusCode = [int]$errorResponse.StatusCode
            $errorResponse.Close()
            $results.Add([pscustomobject]@{
                id = $q.id; category = $q.category; question = $q.question;
                ok = $false; error = "HTTP $statusCode $errorText";
                tools = @(); firstDeltaMs = $null; totalMs = [int]$watch.ElapsedMilliseconds;
            })
            Write-Host "[FAIL] $($q.id) HTTP $statusCode" -ForegroundColor Red
            continue
        }
        $sse = Read-Sse $response $watch
        $response.Close()
        $watch.Stop()
        $tools = @($sse.Events | Where-Object { $_.event -eq "tool_start" } | ForEach-Object { $_.data.tool })
        $toolEnds = @($sse.Events | Where-Object { $_.event -eq "tool_end" })
        $toolOk = @($toolEnds | Where-Object { $_.data.ok -eq $true }).Count
        $done = $sse.Events | Where-Object { $_.event -eq "done" } | Select-Object -First 1
        $expected = @($q.expectTools)
        $missing = @($expected | Where-Object { $tools -notcontains $_ })
        $ok = ($null -ne $done) -and ($missing.Count -eq 0) -and ($sse.Answer.Trim().Length -gt 0)
        $results.Add([pscustomobject]@{
            id = $q.id; category = $q.category; question = $q.question;
            ok = $ok; sessionId = $sse.SessionId; messageId = $sse.MessageId;
            tools = $tools; expectedTools = $expected; missingTools = $missing;
            toolCalls = $toolEnds.Count; toolOk = $toolOk;
            firstDeltaMs = $sse.FirstDeltaMs; totalMs = [int]$watch.ElapsedMilliseconds;
            answer = $sse.Answer;
        })
        if ($ok) { Write-Host "[PASS] $($q.id) tools=$($tools -join ',') first=$($sse.FirstDeltaMs)ms" -ForegroundColor Green }
        else { Write-Host "[FAIL] $($q.id) tools=$($tools -join ',') missing=$($missing -join ',') answerLen=$($sse.Answer.Length)" -ForegroundColor Red }
    }
    catch {
        $results.Add([pscustomobject]@{
            id = $q.id; category = $q.category; question = $q.question;
            ok = $false; error = $_.Exception.Message; tools = @();
            firstDeltaMs = $null; totalMs = [int]$watch.ElapsedMilliseconds;
        })
        Write-Host "[FAIL] $($q.id) $($_.Exception.Message)" -ForegroundColor Red
    }
}

$total = $results.Count
$passed = @($results | Where-Object { $_.ok }).Count
$toolCalls = ($results | Measure-Object -Property toolCalls -Sum).Sum
$toolOk = ($results | Measure-Object -Property toolOk -Sum).Sum
$successRate = if ($toolCalls -gt 0) { [math]::Round($toolOk / $toolCalls, 4) } else { 1.0 }
$latencies = @($results | Where-Object { $_.firstDeltaMs -ne $null } | ForEach-Object { [int]$_.firstDeltaMs } | Sort-Object)
$p95 = if ($latencies.Count -gt 0) { $idx = [math]::Min($latencies.Count - 1, [int][math]::Ceiling($latencies.Count * 0.95) - 1); $latencies[$idx] } else { $null }

$report = [pscustomobject]@{
    generatedAt = (Get-Date).ToString("s")
    apiBaseUrl = $ApiBaseUrl
    userId = $userId
    total = $total
    passed = $passed
    toolCalls = $toolCalls
    toolOk = $toolOk
    toolSuccessRate = $successRate
    firstDeltaP95Ms = $p95
    results = $results
}
[System.IO.File]::WriteAllText((Join-Path $Root $OutFile), ($report | ConvertTo-Json -Depth 8),
    (New-Object System.Text.UTF8Encoding($false)))

Write-Host ""
Write-Host "== 回归结果：$passed/$total 通过，工具成功率 $successRate，首字 P95 ${p95}ms ==" -ForegroundColor Cyan
Write-Host "   报告：$OutFile"
if ($passed -lt $total) { exit 1 }
exit 0
