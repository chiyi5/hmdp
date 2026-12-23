<#
  MQ 健康检查与阈值告警（M1-08）

  原则：fail-closed。指标不存在 ≠ 指标为 0。
  - 先检查 hmdp.mq.metrics.available，为 0/缺失说明采集未成功，默认判 FAIL；
  - 只有显式传 -AllowMissingMetrics 才降级为 WARN（仅用于 M1-A 通道阶段）。

  用法：
    powershell -ExecutionPolicy Bypass -File .\scripts\check-mq-health.ps1
    powershell -ExecutionPolicy Bypass -File .\scripts\check-mq-health.ps1 -AllowMissingMetrics

  退出码：0 正常；1 有指标缺失或超过阈值
#>
param(
    [string]$BaseUrl = "http://127.0.0.1:8081",
    [long]$BacklogThreshold = 1000,
    [long]$DlqThreshold = 0,
    [double]$SendFailureRateThreshold = 0.05,
    [switch]$AllowMissingMetrics,
    [string[]]$Groups = @(
        "hmdp-order-consumer",
        "hmdp-timeout-consumer",
        "hmdp-profile-consumer",
        "hmdp-index-consumer",
        "hmdp-audit-consumer"
    )
)

$ErrorActionPreference = "Stop"
$script:fail = 0
$script:warn = 0

function Get-MetricValue([string]$Name, [hashtable]$Tags) {
    $url = "$BaseUrl/actuator/metrics/$Name"
    if ($Tags -and $Tags.Count -gt 0) {
        $pairs = @()
        foreach ($key in $Tags.Keys) {
            $pairs += ("tag=" + $key + ":" + $Tags[$key])
        }
        $url = $url + "?" + ($pairs -join "&")
    }
    try {
        $resp = Invoke-RestMethod -Uri $url -TimeoutSec 5
        $value = $resp.measurements | Where-Object { $_.statistic -eq "VALUE" } | Select-Object -First 1
        if ($null -eq $value) { return $null }
        return [double]$value.value
    } catch {
        # 指标 404 或服务不可达都返回 null，由调用方决定是 FAIL 还是 WARN
        return $null
    }
}

function Fail([string]$Message) {
    Write-Host "[FAIL] $Message" -ForegroundColor Red
    $script:fail++
}

function Warn([string]$Message) {
    Write-Host "[WARN] $Message" -ForegroundColor Yellow
    $script:warn++
}

function Pass([string]$Message) {
    Write-Host "[PASS] $Message" -ForegroundColor Green
}

function HandleMissing([string]$Message) {
    if ($AllowMissingMetrics) {
        Warn ($Message + "（-AllowMissingMetrics 已放行）")
    } else {
        Fail ($Message + "；指标不存在不能当作 0，请确认消费者已上线或使用 -AllowMissingMetrics")
    }
}

Write-Host "== MQ 指标检查（$BaseUrl）==" -ForegroundColor Cyan

$ok = Get-MetricValue "hmdp.mq.send" @{ status = "SEND_OK" }
$failed = Get-MetricValue "hmdp.mq.send" @{ status = "SEND_FAILED" }
$unknown = Get-MetricValue "hmdp.mq.send" @{ status = "SEND_UNKNOWN" }

if ($null -eq $ok -and $null -eq $failed -and $null -eq $unknown) {
    HandleMissing "发送指标缺失（服务尚未发送任何消息）"
} else {
    if ($null -eq $ok) { $ok = 0 }
    if ($null -eq $failed) { $failed = 0 }
    if ($null -eq $unknown) { $unknown = 0 }
    $total = $ok + $failed + $unknown
    if ($total -le 0) {
        Warn "发送计数为 0，无法计算失败率"
    } else {
        $rate = ($failed + $unknown) / $total
        $msg = ("发送总数={0} 失败={1} 未知={2} 失败率={3:P1}" -f $total, $failed, $unknown, $rate)
        if ($rate -gt $SendFailureRateThreshold) {
            Fail ($msg + "，超过阈值 $SendFailureRateThreshold")
        } else {
            Pass $msg
        }
    }
}

foreach ($group in $Groups) {
    $available = Get-MetricValue "hmdp.mq.metrics.available" @{ group = $group }
    if ($null -eq $available -or $available -lt 1) {
        HandleMissing "group=$group 的 MQ 指标不可用（采集未成功或消费组未上线）"
        continue
    }

    $backlog = Get-MetricValue "hmdp.mq.backlog" @{ group = $group }
    if ($null -eq $backlog) {
        HandleMissing "group=$group 缺少 backlog 指标"
    } elseif ($backlog -gt $BacklogThreshold) {
        Fail "消费堆积 group=$group backlog=$backlog 超过阈值 $BacklogThreshold"
    } else {
        Pass "消费堆积 group=$group backlog=$backlog"
    }

    $dlq = Get-MetricValue "hmdp.mq.dlq.messages" @{ group = $group }
    if ($null -eq $dlq) {
        HandleMissing "group=$group 缺少死信数量指标"
    } elseif ($dlq -gt $DlqThreshold) {
        Fail "死信数量 group=$group dlq=$dlq 超过阈值 $DlqThreshold"
    } else {
        Pass "死信数量 group=$group dlq=$dlq"
    }
}

Write-Host ""
if ($script:fail -gt 0) {
    Write-Host "MQ 检查未通过：$($script:fail) 项失败，$($script:warn) 项告警" -ForegroundColor Red
    exit 1
}
if ($AllowMissingMetrics -and $script:warn -gt 0) {
    Write-Host "指标检查已放行 $($script:warn) 项缺失，退出码 0；该结果不作为 G1-A / G1-B 的指标证据。" -ForegroundColor Yellow
    exit 0
}
Write-Host "===== MQ 指标全部正常 =====" -ForegroundColor Green
