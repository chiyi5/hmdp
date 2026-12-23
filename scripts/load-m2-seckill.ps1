<#
  M2 接单压测（不需要 k6）
  2,000 VU 只把“不超卖、订单与库存一致”当门禁；P50/P95/P99 如实记录，不设通过线（留给 M7-07）。
  结束后自动跑 verify-seckill.ps1 核对库存/订单/Redis 三方一致。

  用法：
    powershell -ExecutionPolicy Bypass -File .\scripts\load-m2-seckill.ps1 -Total 2000 -Concurrency 200
#>
param(
    [string]$BaseUrl = "http://127.0.0.1:8080",
    [string]$TokensFile = "target\m2-tokens.txt",
    [long]$VoucherId = 0,
    [int]$Stock = 100,
    [int]$Total = 2000,
    [int]$Concurrency = 200
)

$ErrorActionPreference = "Stop"
Add-Type -AssemblyName System.Net.Http
$Root = Split-Path -Parent $PSScriptRoot
Set-Location $Root
$evidenceDir = Join-Path $Root "docs\evidence"
New-Item -ItemType Directory -Force -Path $evidenceDir | Out-Null
$transcript = Join-Path $evidenceDir ("m2-load-" + (Get-Date -Format "yyyyMMdd-HHmmss") + ".log")
Start-Transcript -Path $transcript -Force | Out-Null

if (-not (Test-Path $TokensFile)) {
    throw "缺少 token 文件：$TokensFile（先执行 scripts\gen-m2-tokens.ps1）"
}

function Read-EnvFile {
    $path = Join-Path $env:USERPROFILE ".hmdp\hmdp.env"
    $values = @{ DB_USER = "root"; DB_PASSWORD = "" }
    if (Test-Path $path) {
        foreach ($line in Get-Content $path) {
            if ($line -match '^\s*DB_USER=(.*)$') { $values.DB_USER = $matches[1].Trim() }
            if ($line -match '^\s*DB_PASSWORD=(.*)$') { $values.DB_PASSWORD = $matches[1].Trim() }
        }
    }
    return $values
}
function Resolve-Mysql {
    $cmd = Get-Command mysql -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    foreach ($c in @("C:\Program Files\MySQL\MySQL Server 8.0\bin\mysql.exe",
                     "C:\Program Files\MySQL\MySQL Server 5.7\bin\mysql.exe")) {
        if (Test-Path $c) { return $c }
    }
    return $null
}

$tokens = @((Get-Content $TokensFile -Raw).Split(',') | ForEach-Object { $_.Trim() } | Where-Object { $_ })
if ($tokens.Count -eq 0) { throw "token 文件为空：$TokensFile" }

# access token 只有 15 分钟；文件超过 10 分钟就自动重新登录一遍
$ageMinutes = ((Get-Date) - (Get-Item $TokensFile).LastWriteTime).TotalMinutes
if ($ageMinutes -gt 10) {
    Write-Host "token 已生成 $([int]$ageMinutes) 分钟，自动重新生成 $($tokens.Count) 个..." -ForegroundColor Yellow
    & powershell -NoProfile -ExecutionPolicy Bypass -File (Join-Path $PSScriptRoot "gen-m2-tokens.ps1") `
        -Count $tokens.Count -BaseUrl $BaseUrl -OutFile $TokensFile
    if ($LASTEXITCODE -ne 0) { throw "token 重新生成失败" }
    $tokens = @((Get-Content $TokensFile -Raw).Split(',') | ForEach-Object { $_.Trim() } | Where-Object { $_ })
    if ($tokens.Count -eq 0) { throw "重新生成的 token 文件为空" }
}
Write-Host "加载 token：$($tokens.Count) 个" -ForegroundColor Cyan

$rateLine = Select-String -Path (Join-Path $Root "target\logs\hmdp.log") -Pattern "秒杀限流配置" -ErrorAction SilentlyContinue | Select-Object -Last 1
if ($rateLine) { Write-Host "应用限流配置：$($rateLine.Line)" }

$mysql = Resolve-Mysql
$envInfo = Read-EnvFile
if ($mysql) { $env:MYSQL_PWD = $envInfo.DB_PASSWORD }

# 清掉上一次测试残留的限流桶（TTL 10s，容量恢复需要整秒）
$redisCli = (Get-Command redis-cli -ErrorAction SilentlyContinue).Source
if (-not $redisCli) {
    foreach ($c in @("C:\Program Files\Redis\redis-cli.exe", "C:\Program Files\Redis\redis-cli")) {
        if (Test-Path $c) { $redisCli = $c; break }
    }
}
if ($redisCli) {
    $rateKeys = @(& $redisCli -h 127.0.0.1 -p 6379 --scan --pattern "seckill:rate:*" 2>$null)
    if ($rateKeys.Count -gt 0) {
        & $redisCli -h 127.0.0.1 -p 6379 DEL @rateKeys | Out-Null
        Write-Host "已清理限流桶 $($rateKeys.Count) 个" -ForegroundColor Cyan
    } else {
        Write-Host "未发现残留限流桶" -ForegroundColor Cyan
    }
} else {
    Write-Host "[WARN] 未找到 redis-cli，跳过限流桶清理" -ForegroundColor Yellow
}

if ($VoucherId -le 0) {
    $payload = @{
        shopId = 1; title = "压测券 " + (Get-Date -Format "HHmmss"); subTitle = "load"
        rules = "load"; payValue = 1; actualValue = 10; type = 1; stock = $Stock
        beginTime = (Get-Date).AddMinutes(-1).ToString("yyyy-MM-dd HH:mm:ss")
        endTime = (Get-Date).AddDays(1).ToString("yyyy-MM-dd HH:mm:ss")
    } | ConvertTo-Json
    $created = Invoke-RestMethod -Uri "$BaseUrl/api/voucher/seckill" -Method Post -ContentType "application/json" -Body $payload
    if (-not $created.success) { throw "建券失败：$($created.errorMsg)" }
    $VoucherId = [long]$created.data
    Write-Host "创建压测券 voucherId=$VoucherId stock=$Stock" -ForegroundColor Green
}

# C# 压测器：每个请求独立计时，得到真实 P50/P95/P99（PowerShell 里做 2000 并发计时不可靠）
$cs = @'
using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Net.Http;
using System.Net.Http.Headers;
using System.Threading.Tasks;

public class HmdpLoadResult {
    public int Status;
    public double Ms;
}

public static class HmdpLoadRunner {
    public static HmdpLoadResult[] Run(string url, string[] tokens, int total, int concurrency) {
        var handler = new HttpClientHandler();
        handler.MaxConnectionsPerServer = Math.Max(concurrency, 100);
        handler.UseProxy = false;
        using (var client = new HttpClient(handler)) {
            client.Timeout = TimeSpan.FromSeconds(15);
            var results = new List<HmdpLoadResult>(total);
            for (int sent = 0; sent < total; sent += concurrency) {
                int batch = Math.Min(concurrency, total - sent);
                var tasks = new Task<HmdpLoadResult>[batch];
                for (int j = 0; j < batch; j++) {
                    tasks[j] = OneAsync(client, url, tokens[(sent + j) % tokens.Length]);
                }
                Task.WaitAll(tasks);
                foreach (var t in tasks) { results.Add(t.Result); }
            }
            return results.ToArray();
        }
    }

    static async Task<HmdpLoadResult> OneAsync(HttpClient client, string url, string token) {
        var sw = Stopwatch.StartNew();
        int status = 0;
        try {
            var req = new HttpRequestMessage(HttpMethod.Post, url);
            req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", token);
            var resp = await client.SendAsync(req).ConfigureAwait(false);
            status = (int)resp.StatusCode;
            resp.Dispose();
        } catch {
            status = 0;
        }
        sw.Stop();
        return new HmdpLoadResult { Status = status, Ms = sw.Elapsed.TotalMilliseconds };
    }
}
'@
# PS 5.1 的 Add-Type 不会自动引用 System.Net.Http，必须显式给出
$refs = @([System.Net.Http.HttpClient].Assembly.Location)
Add-Type -TypeDefinition $cs -Language CSharp -ReferencedAssemblies $refs

$statusCounts = @{}
$durations = New-Object System.Collections.Generic.List[double]
$totalElapsed = [System.Diagnostics.Stopwatch]::StartNew()
$url = "$BaseUrl/api/voucher-order/seckill/$VoucherId"
$results = [HmdpLoadRunner]::Run($url, [string[]]$tokens, $Total, $Concurrency)
$totalElapsed.Stop()
foreach ($r in $results) {
    if (-not $statusCounts.ContainsKey($r.Status)) { $statusCounts[$r.Status] = 0 }
    $statusCounts[$r.Status]++
    $durations.Add($r.Ms)
}

$seconds = [Math]::Max($totalElapsed.Elapsed.TotalSeconds, 0.001)
$sorted = @($durations | Sort-Object)
function Percentile([double[]]$values, [double]$p) {
    if ($values.Count -eq 0) { return 0 }
    $index = [Math]::Min([int][Math]::Ceiling($p * ($values.Count - 1)), $values.Count - 1)
    return $values[$index]
}

Write-Host ""
Write-Host "===== 压测结果 =====" -ForegroundColor Cyan
Write-Host ("总请求：{0}  并发：{1}  总耗时：{2:N2}s  吞吐：{3:N0} req/s" -f $Total, $Concurrency, $seconds, ($Total / $seconds))
Write-Host ("延迟：P50={0:N1}ms P95={1:N1}ms P99={2:N1}ms Max={3:N1}ms（仅记录，不作为 G2 门禁）" -f `
    (Percentile $sorted 0.50), (Percentile $sorted 0.95), (Percentile $sorted 0.99), ($sorted[-1]))
foreach ($code in ($statusCounts.Keys | Sort-Object)) {
    Write-Host ("  HTTP {0}: {1}" -f $code, $statusCounts[$code])
}

$accepted = 0
if ($statusCounts.ContainsKey(202)) { $accepted = $statusCounts[202] }
Write-Host "接单成功（202）：$accepted"
$scriptFailed = $false
if ($accepted -le $Stock) {
    Write-Host "[PASS] 接单数不超过库存 $Stock" -ForegroundColor Green
} else {
    Write-Host "[FAIL] 接单数 $accepted 超过库存 $Stock" -ForegroundColor Red
    $scriptFailed = $true
}
if ($statusCounts.ContainsKey(401)) {
    Write-Host "[FAIL] 存在 $($statusCounts[401]) 个 401：token 已过期或无效" -ForegroundColor Red
    $scriptFailed = $true
}
if ($statusCounts.ContainsKey(429)) {
    Write-Host "[FAIL] 存在 $($statusCounts[429]) 个 429：限流未放宽，检查 SECKILL_RATE_LIMIT / CAPACITY" -ForegroundColor Red
    $scriptFailed = $true
}
if ($accepted -eq 0) {
    Write-Host "[FAIL] 没有成功接单，压测结果无意义" -ForegroundColor Red
    $scriptFailed = $true
}
$serverErrors = 0
foreach ($code in $statusCounts.Keys) { if ($code -ge 500) { $serverErrors += $statusCounts[$code] } }
if ($serverErrors -eq 0) { Write-Host "[PASS] 无 5xx" -ForegroundColor Green }
else { Write-Host "[FAIL] 存在 $serverErrors 个 5xx" -ForegroundColor Red; $scriptFailed = $true }

# 给消费者一点时间把队列里的订单落完，再做一致性核对
Write-Host "等待消费者落单（最多 60s）..."
if ($mysql -and $accepted -gt 0) {
    $deadline = (Get-Date).AddSeconds(60)
    $orders = 0
    while ((Get-Date) -lt $deadline) {
        $orders = [int](& $mysql --host=127.0.0.1 --user=$($envInfo.DB_USER) --database=hmpd `
            --skip-column-names --batch -e "SELECT COUNT(1) FROM tb_voucher_order WHERE voucher_id=$VoucherId AND status IN (1,2,3);")
        if ($orders -ge $accepted) { break }
        Start-Sleep -Seconds 2
    }
    if ($orders -ge $accepted) {
        Write-Host "[PASS] 已落单 $orders / 接单 $accepted" -ForegroundColor Green
    } else {
        Write-Host "[FAIL] 已落单 $orders，少于接单数 $accepted" -ForegroundColor Red
        $scriptFailed = $true
    }
} else {
    Start-Sleep -Seconds 10
}

Write-Host ""
& powershell -NoProfile -ExecutionPolicy Bypass -File (Join-Path $PSScriptRoot "verify-seckill.ps1") -VoucherId $VoucherId
if ($LASTEXITCODE -ne 0) { $scriptFailed = $true }

Stop-Transcript | Out-Null
Write-Host ""
Write-Host "证据日志：$transcript" -ForegroundColor Green
if ($scriptFailed) { exit 1 }
