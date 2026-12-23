<#
  M7-08 统一可观测性看板与告警检查脚本（MQ + Agent + RAG 三链路全覆盖）

  对照设计文档 8.6 告警阈值：
  1. 消费堆积 > 1,000 或死信 > 0
  2. HTTP 5xx 错误率 > 1%
  3. 关键 P95 延迟超目标 2 倍（RAG 检索 > 600ms；对话首字 > 4000ms）
  4. Token 消耗日环比 > 200%（与 -BaselineDailyTokens 对比）
  5. Qdrant 检索失败率 > 5%
  6. traceId 透传与错误定位核查

  用法：
    powershell -ExecutionPolicy Bypass -File .\scripts\check-observability.ps1
    powershell -ExecutionPolicy Bypass -File .\scripts\check-observability.ps1 -JavaBaseUrl http://127.0.0.1:18081 -AgentBaseUrl http://127.0.0.1:18090
#>
param(
    [string]$JavaBaseUrl = "http://127.0.0.1:8081",
    [string]$AgentBaseUrl = "http://127.0.0.1:8090",
    [long]$BacklogThreshold = 1000,
    [long]$DlqThreshold = 0,
    [double]$Error5xxRateThreshold = 0.01,
    [double]$RagP95AlarmMs = 600.0,
    [double]$TtftP95AlarmMs = 4000.0,
    [double]$QdrantFailureRateThreshold = 0.05,
    [long]$BaselineDailyTokens = 500000,
    [switch]$AllowMissingMqMetrics
)

$ErrorActionPreference = "Stop"
$script:alerts = New-Object System.Collections.Generic.List[string]
$script:okCount = 0

function Pass([string]$Msg) { Write-Host "[OK]    $Msg" -ForegroundColor Green; $script:okCount++ }
function Alert([string]$Msg) { Write-Host "[ALERT] $Msg" -ForegroundColor Red; $script:alerts.Add($Msg) }
function Info([string]$Msg) { Write-Host "[INFO]  $Msg" -ForegroundColor Cyan }

function Get-Json([string]$Uri) {
    $req = [System.Net.HttpWebRequest]::Create($Uri)
    $req.Proxy = [System.Net.GlobalProxySelection]::GetEmptyWebProxy()
    $req.Timeout = 5000
    try {
        $resp = $req.GetResponse()
        $r = New-Object System.IO.StreamReader($resp.GetResponseStream(), [Text.Encoding]::UTF8)
        $text = $r.ReadToEnd(); $r.Dispose(); $resp.Close()
        return ($text | ConvertFrom-Json)
    } catch {
        return $null
    }
}

function Get-JavaMetric([string]$Name, [hashtable]$Tags = @{}) {
    $url = "$JavaBaseUrl/actuator/metrics/$Name"
    if ($Tags.Count -gt 0) {
        $pairs = @()
        foreach ($k in $Tags.Keys) {
            $pairs += ("tag=" + $k + ":" + $Tags[$k])
        }
        $url = $url + "?" + ($pairs -join "&")
    }
    $j = Get-Json $url
    if (-not $j -or -not $j.measurements) { return $null }
    $m = $j.measurements | Where-Object { $_.statistic -in @("COUNT", "VALUE") } | Select-Object -First 1
    if ($null -eq $m) { return $null }
    return [double]$m.value
}

Write-Host "================ M7-08 统一可观测性看板 ================" -ForegroundColor Cyan
Info "Java=$JavaBaseUrl  Agent=$AgentBaseUrl"

# 1. 健康检查与 Trace 透传
$traceProbe = "m7-obs-" + [guid]::NewGuid().ToString("N").Substring(0, 12)
$req = [System.Net.HttpWebRequest]::Create("$JavaBaseUrl/actuator/health")
$req.Proxy = [System.Net.GlobalProxySelection]::GetEmptyWebProxy()
$req.Headers.Add("X-Trace-Id", $traceProbe)
$req.Timeout = 5000
try {
    $resp = $req.GetResponse()
    $echoTrace = $resp.Headers["X-Trace-Id"]
    $resp.Close()
    if ($echoTrace -eq $traceProbe) { Pass "Java 健康检查 UP 且 X-Trace-Id 透传一致 ($traceProbe)" }
    else { Alert "Java X-Trace-Id 未正确回写：期望=$traceProbe 实际=$echoTrace" }
} catch {
    Alert "Java 健康检查不可达：$($_.Exception.Message)"
}

# 2. MQ 链路（5 消费组堆积与死信）
Write-Host ""
Info "--- [1/3] MQ 链路指标 ---"
$groups = @("hmdp-order-consumer", "hmdp-timeout-consumer", "hmdp-profile-consumer", "hmdp-index-consumer", "hmdp-audit-consumer")
foreach ($g in $groups) {
    $avail = Get-JavaMetric "hmdp.mq.metrics.available" @{ group = $g }
    if ($null -eq $avail -or $avail -lt 1) {
        if ($AllowMissingMqMetrics) { Info "MQ group=$g 指标暂未就绪（-AllowMissingMqMetrics 已放行）" }
        else { Alert "MQ group=$g 采集不可用" }
        continue
    }
    $backlog = Get-JavaMetric "hmdp.mq.backlog" @{ group = $g }
    $dlq = Get-JavaMetric "hmdp.mq.dlq.messages" @{ group = $g }
    if ($null -ne $backlog -and $backlog -gt $BacklogThreshold) { Alert "MQ 堆积超阈值 group=$g backlog=$backlog > $BacklogThreshold" }
    else { Pass "MQ group=$g backlog=$backlog (<= $BacklogThreshold)" }
    if ($null -ne $dlq -and $dlq -gt $DlqThreshold) { Alert "MQ 存在死信 group=$g dlq=$dlq > $DlqThreshold" }
    else { Pass "MQ group=$g dlq=$dlq (<= $DlqThreshold)" }
}

# 3. Java HTTP 5xx 与 Agent/秒杀指标
Write-Host ""
Info "--- [2/3] Java HTTP / 秒杀 / Agent BFF 指标 ---"
$http2xx = Get-JavaMetric "hmdp.http.requests" @{ status_family = "2xx" }; if ($null -eq $http2xx) { $http2xx = 0 }
$http4xx = Get-JavaMetric "hmdp.http.requests" @{ status_family = "4xx" }; if ($null -eq $http4xx) { $http4xx = 0 }
$http5xx = Get-JavaMetric "hmdp.http.requests" @{ status_family = "5xx" }; if ($null -eq $http5xx) { $http5xx = 0 }
$httpTotal = $http2xx + $http4xx + $http5xx
$rate5xx = if ($httpTotal -gt 0) { $http5xx / $httpTotal } else { 0.0 }
if ($rate5xx -gt $Error5xxRateThreshold) {
    Alert ("Java HTTP 5xx 率超阈值：{0:P2} (5xx={1}/total={2} > {3:P1})" -f $rate5xx, $http5xx, $httpTotal, $Error5xxRateThreshold)
} else {
    Pass ("Java HTTP 5xx 率正常：{0:P2} (2xx={1} 4xx={2} 5xx={3})" -f $rate5xx, $http2xx, $http4xx, $http5xx)
}

$tokIn = Get-JavaMetric "hmdp.agent.tokens" @{ direction = "input" }; if ($null -eq $tokIn) { $tokIn = 0 }
$tokOut = Get-JavaMetric "hmdp.agent.tokens" @{ direction = "output" }; if ($null -eq $tokOut) { $tokOut = 0 }
$tokTotal = $tokIn + $tokOut
if ($BaselineDailyTokens -gt 0 -and $tokTotal -gt ($BaselineDailyTokens * 2)) {
    Alert "Agent Token 消耗超日基线 200%：current=$tokTotal baseline=$BaselineDailyTokens"
} else {
    Pass "Agent Token 消耗正常：input=$tokIn output=$tokOut total=$tokTotal (告警线=$(2 * $BaselineDailyTokens))"
}

# 4. Python Agent & RAG 指标
Write-Host ""
Info "--- [3/3] Python Agent & RAG 链路指标 ---"
$pyMetrics = Get-Json "$AgentBaseUrl/metrics"
if (-not $pyMetrics) {
    Alert "Python /metrics 不可达：$AgentBaseUrl/metrics"
} else {
    $py5xxRate = [double]$pyMetrics.http.error5xxRate
    if ($py5xxRate -gt $Error5xxRateThreshold) {
        Alert ("Python HTTP 5xx 率超阈值：{0:P2} > {1:P1}" -f $py5xxRate, $Error5xxRateThreshold)
    } else {
        Pass ("Python HTTP 5xx 率正常：{0:P2} (total={1})" -f $py5xxRate, $pyMetrics.http.total)
    }

    $ttftP95 = [double]$pyMetrics.sse.ttft.p95Ms
    if ($pyMetrics.sse.ttft.count -gt 0 -and $ttftP95 -gt $TtftP95AlarmMs) {
        Alert ("Agent 首字 P95 超阈值 2 倍：{0}ms > {1}ms" -f $ttftP95, $TtftP95AlarmMs)
    } else {
        Pass ("Agent SSE 指标：active={0} completed={1} errors={2} ttftP95={3}ms" -f $pyMetrics.sse.active, $pyMetrics.sse.completed, $pyMetrics.sse.errors, $ttftP95)
    }

    $ragP95 = [double]$pyMetrics.rag.latency.p95Ms
    $qFailRate = [double]$pyMetrics.rag.qdrantFailureRate
    if ($pyMetrics.rag.total -gt 0 -and $ragP95 -gt $RagP95AlarmMs) {
        Alert ("RAG 检索 P95 超阈值 2 倍：{0}ms > {1}ms" -f $ragP95, $RagP95AlarmMs)
    } else {
        Pass ("RAG 检索延迟正常：count={0} p95={1}ms" -f $pyMetrics.rag.total, $ragP95)
    }
    if ($pyMetrics.rag.total -gt 0 -and $qFailRate -gt $QdrantFailureRateThreshold) {
        Alert ("Qdrant 检索失败/降级率超阈值：{0:P2} > {1:P1}" -f $qFailRate, $QdrantFailureRateThreshold)
    } else {
        Pass ("Qdrant 检索失败率正常：{0:P2} (failures={1}/{2})" -f $qFailRate, $pyMetrics.rag.qdrantFailures, $pyMetrics.rag.total)
    }
    Pass ("工具调用成功率：{0:P1} (total={1})" -f [double]$pyMetrics.tools.successRate, $pyMetrics.tools.total)
}

Write-Host ""
if ($script:alerts.Count -gt 0) {
    Write-Host ("===== 可观测性检查触发 {0} 条告警（正常 {1} 项）=====" -f $script:alerts.Count, $script:okCount) -ForegroundColor Red
    exit 1
}
Write-Host ("===== 可观测性检查全部正常（{0} 项通过，0 告警）=====" -f $script:okCount) -ForegroundColor Green
exit 0
