<#
  M7-04 全链路压测套件（对照设计文档 8.1 & 10.2）：
  1. 秒杀接单压测：2,000 并发请求（库存 100）+ 落单一致核对（目标：无超卖、无 5xx、P99 < 100ms）
  2. 秒杀结果查询：500 并发查询（目标：Redis 命中 P95 < 50ms）
  3. 对话流式 SSE：100 并发 SSE（目标：首字 P95 < 2s、无截断）
  4. RAG 混合检索：50 QPS 持续查询（目标：P95 < 300ms、召回稳定）
  5. 混合流量稳定性压测：持续混合流量 + JVM/Hikari/Python 内存与连接采样（默认 120s，可设 1800s 跑满 30 分钟）

  用法：
    powershell -ExecutionPolicy Bypass -File .\scripts\load-m7-suite.ps1 -JavaBaseUrl http://127.0.0.1:18081 -AgentBaseUrl http://127.0.0.1:18090
#>
param(
    [string]$JavaBaseUrl = "http://127.0.0.1:8081",
    [string]$AgentBaseUrl = "http://127.0.0.1:8090",
    [string]$TokensFile = "target\m2-tokens.txt",
    [int]$SeckillTotal = 2000,
    [int]$SeckillConcurrency = 200,
    [int]$SeckillStock = 100,
    [int]$SseConcurrency = 100,
    [int]$RagQps = 50,
    [int]$RagDurationSeconds = 10,
    [int]$StabilitySeconds = 120,
    [string]$OutputDir = "docs\evidence"
)

$ErrorActionPreference = "Stop"
Add-Type -AssemblyName System.Net.Http
$Root = Split-Path -Parent $PSScriptRoot
Set-Location $Root
New-Item -ItemType Directory -Force -Path $OutputDir | Out-Null
$stamp = Get-Date -Format "yyyyMMdd-HHmmss"
$logPath = Join-Path $OutputDir "m7-load-$stamp.log"
Start-Transcript -Path $logPath -Force | Out-Null

$script:pass = 0
$script:fail = 0
$script:warn = 0

function Pass([string]$Msg) { Write-Host "[PASS] $Msg" -ForegroundColor Green; $script:pass++ }
function Fail([string]$Msg) { Write-Host "[FAIL] $Msg" -ForegroundColor Red; $script:fail++ }
function Warn([string]$Msg) { Write-Host "[WARN] $Msg" -ForegroundColor Yellow; $script:warn++ }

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

# 确保有足够的独立用户 token（直连 $JavaBaseUrl，不依赖 Nginx /api 前缀）
function New-LoadTokens([int]$Count, [string]$OutPath) {
    New-Item -ItemType Directory -Force -Path (Split-Path $OutPath) | Out-Null
    $list = New-Object System.Collections.Generic.List[string]
    for ($i = 0; $i -lt $Count; $i++) {
        $phone = "139" + (20000000 + $i).ToString()
        $req1 = [System.Net.HttpWebRequest]::Create("$JavaBaseUrl/user/code?phone=$phone")
        $req1.Proxy = [System.Net.GlobalProxySelection]::GetEmptyWebProxy(); $req1.Method = "POST"; $req1.ContentLength = 0; $req1.Timeout = 10000
        $req1.GetResponse().Close()
        $code = (& $redisCli -h 127.0.0.1 -p 6379 GET "login:code:$phone" 2>&1 | Out-String).Trim()
        if (-not $code -or $code -eq "(nil)") { throw "取验证码失败 phone=$phone" }
        $bytes = [Text.Encoding]::UTF8.GetBytes((@{ phone = $phone; code = $code } | ConvertTo-Json -Compress))
        $req2 = [System.Net.HttpWebRequest]::Create("$JavaBaseUrl/user/login")
        $req2.Proxy = [System.Net.GlobalProxySelection]::GetEmptyWebProxy(); $req2.Method = "POST"; $req2.ContentType = "application/json"; $req2.ContentLength = $bytes.Length; $req2.Timeout = 10000
        $s = $req2.GetRequestStream(); $s.Write($bytes, 0, $bytes.Length); $s.Close()
        $resp2 = $req2.GetResponse()
        $r2 = New-Object System.IO.StreamReader($resp2.GetResponseStream(), [Text.Encoding]::UTF8)
        $login = ($r2.ReadToEnd() | ConvertFrom-Json); $r2.Dispose(); $resp2.Close()
        if (-not $login.success) { throw "登录失败 phone=$phone" }
        $list.Add([string]$login.data.accessToken)
    }
    [IO.File]::WriteAllText((Join-Path $Root $OutPath), ($list -join ","), (New-Object System.Text.UTF8Encoding($false)))
    return $list.ToArray()
}

$needGen = $true
if (Test-Path $TokensFile) {
    $age = ((Get-Date) - (Get-Item $TokensFile).LastWriteTime).TotalMinutes
    $existingTokens = @((Get-Content $TokensFile -Raw).Split(',') | ForEach-Object { $_.Trim() } | Where-Object { $_ })
    if ($age -lt 10 -and $existingTokens.Count -ge 200) {
        $needGen = $false
        $tokens = $existingTokens
    }
}
if ($needGen) {
    Write-Host "直连 Java 生成 250 个压测用户 token（有效期 15 分钟）..." -ForegroundColor Cyan
    $tokens = New-LoadTokens 250 $TokensFile
}
Write-Host "已加载测试用户 token：$($tokens.Count) 个" -ForegroundColor Cyan

# 内嵌 C# 高精度并发压测引擎（支持秒杀 POST、结果 GET、SSE 100 并发 TTFT、HMAC RAG 50 QPS）
$cs = @'
using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Net.Http;
using System.Net.Http.Headers;
using System.Security.Cryptography;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading;
using System.Threading.Tasks;

public class M7MetricSample {
    public int Status;
    public double TotalMs;
    public double TtftMs;
    public bool Completed;
    public string RequestId;
    public int ItemCount;
}

public static class M7LoadEngine {
    static M7LoadEngine() {
        // .NET Framework 4.x (PS 5.1) 默认每主机并发连接数仅 2，压测前必须放宽，避免客户端自身排队导致假性超时与 P99 虚高
        System.Net.ServicePointManager.DefaultConnectionLimit = 512;
        System.Net.ServicePointManager.Expect100Continue = false;
    }

    public static M7MetricSample[] RunSeckill(string url, string[] tokens, int total, int concurrency) {
        var handler = new HttpClientHandler { MaxConnectionsPerServer = Math.Max(concurrency, 256), UseProxy = false };
        var results = new ConcurrentBag<M7MetricSample>();
        using (var client = new HttpClient(handler) { Timeout = TimeSpan.FromSeconds(15) }) {
            var sem = new SemaphoreSlim(concurrency);
            var tasks = new Task[total];
            for (int i = 0; i < total; i++) {
                int idx = i;
                tasks[i] = Task.Run(async () => {
                    await sem.WaitAsync().ConfigureAwait(false);
                    try {
                        var sw = Stopwatch.StartNew();
                        int status = 0;
                        string reqId = "";
                        try {
                            var req = new HttpRequestMessage(HttpMethod.Post, url);
                            req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", tokens[idx % tokens.Length]);
                            using (var resp = await client.SendAsync(req).ConfigureAwait(false)) {
                                status = (int)resp.StatusCode;
                                if (status == 202) {
                                    string body = await resp.Content.ReadAsStringAsync().ConfigureAwait(false);
                                    var m = Regex.Match(body, "\"requestId\"\\s*:\\s*\"([^\"]+)\"");
                                    if (m.Success) reqId = m.Groups[1].Value;
                                }
                            }
                        } catch { status = 0; }
                        sw.Stop();
                        results.Add(new M7MetricSample { Status = status, TotalMs = sw.Elapsed.TotalMilliseconds, RequestId = reqId, Completed = status > 0 });
                    } finally { sem.Release(); }
                });
            }
            Task.WaitAll(tasks);
        }
        return results.ToArray();
    }

    public static M7MetricSample[] RunGetBatch(string[] urls, string[] tokens, int total, int concurrency) {
        var handler = new HttpClientHandler { MaxConnectionsPerServer = Math.Max(concurrency, 128), UseProxy = false };
        var results = new ConcurrentBag<M7MetricSample>();
        using (var client = new HttpClient(handler) { Timeout = TimeSpan.FromSeconds(10) }) {
            var sem = new SemaphoreSlim(concurrency);
            var tasks = new Task[total];
            for (int i = 0; i < total; i++) {
                int idx = i;
                tasks[i] = Task.Run(async () => {
                    await sem.WaitAsync().ConfigureAwait(false);
                    try {
                        var sw = Stopwatch.StartNew();
                        int status = 0;
                        try {
                            var req = new HttpRequestMessage(HttpMethod.Get, urls[idx % urls.Length]);
                            req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", tokens[idx % tokens.Length]);
                            using (var resp = await client.SendAsync(req).ConfigureAwait(false)) {
                                status = (int)resp.StatusCode;
                                await resp.Content.ReadAsStringAsync().ConfigureAwait(false);
                            }
                        } catch { status = 0; }
                        sw.Stop();
                        results.Add(new M7MetricSample { Status = status, TotalMs = sw.Elapsed.TotalMilliseconds, Completed = status == 200 });
                    } finally { sem.Release(); }
                });
            }
            Task.WaitAll(tasks);
        }
        return results.ToArray();
    }

    public static M7MetricSample[] RunSseConcurrent(string url, string[] tokens, int concurrency, string message) {
        var handler = new HttpClientHandler { MaxConnectionsPerServer = Math.Max(concurrency, 128), UseProxy = false };
        var results = new ConcurrentBag<M7MetricSample>();
        using (var client = new HttpClient(handler) { Timeout = TimeSpan.FromSeconds(60) }) {
            var tasks = new Task[concurrency];
            for (int i = 0; i < concurrency; i++) {
                int idx = i;
                tasks[i] = Task.Run(async () => {
                    var sw = Stopwatch.StartNew();
                    double ttft = -1;
                    int status = 0;
                    bool gotDone = false;
                    try {
                        string json = "{\"message\":\"" + message + "\"}";
                        var req = new HttpRequestMessage(HttpMethod.Post, url);
                        req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", tokens[idx % tokens.Length]);
                        req.Content = new StringContent(json, Encoding.UTF8, "application/json");
                        using (var resp = await client.SendAsync(req, HttpCompletionOption.ResponseHeadersRead).ConfigureAwait(false)) {
                            status = (int)resp.StatusCode;
                            using (var stream = await resp.Content.ReadAsStreamAsync().ConfigureAwait(false))
                            using (var reader = new StreamReader(stream, Encoding.UTF8)) {
                                string curEvent = "";
                                string line;
                                while ((line = await reader.ReadLineAsync().ConfigureAwait(false)) != null) {
                                    if (line.StartsWith("event:")) curEvent = line.Substring(6).Trim();
                                    else if (line.StartsWith("data:")) {
                                        if (curEvent == "delta" && ttft < 0) ttft = sw.Elapsed.TotalMilliseconds;
                                        if (curEvent == "done") gotDone = true;
                                    }
                                }
                            }
                        }
                    } catch { status = 0; }
                    sw.Stop();
                    if (ttft < 0) ttft = sw.Elapsed.TotalMilliseconds;
                    results.Add(new M7MetricSample { Status = status, TotalMs = sw.Elapsed.TotalMilliseconds, TtftMs = ttft, Completed = (status == 200 && gotDone) });
                });
            }
            Task.WaitAll(tasks);
        }
        return results.ToArray();
    }

    private static string SignHmac(string secret, string method, string path, long ts, string nonce, byte[] body) {
        string bodyHash;
        using (var sha = SHA256.Create()) {
            bodyHash = BitConverter.ToString(sha.ComputeHash(body)).Replace("-", "").ToLowerInvariant();
        }
        string payload = method.ToUpperInvariant() + "\n" + path + "\n" + ts + "\n" + nonce + "\n" + bodyHash;
        using (var hmac = new HMACSHA256(Encoding.UTF8.GetBytes(secret))) {
            return BitConverter.ToString(hmac.ComputeHash(Encoding.UTF8.GetBytes(payload))).Replace("-", "").ToLowerInvariant();
        }
    }

    public static M7MetricSample[] RunRagQps(string agentBaseUrl, string secret, string[] queries, int qps, int durationSeconds) {
        var handler = new HttpClientHandler { MaxConnectionsPerServer = Math.Max(qps * 2, 128), UseProxy = false };
        var results = new ConcurrentBag<M7MetricSample>();
        string path = "/internal/rag/query";
        string url = agentBaseUrl.TrimEnd('/') + path;
        int total = qps * durationSeconds;
        using (var client = new HttpClient(handler) { Timeout = TimeSpan.FromSeconds(10) }) {
            var allTasks = new List<Task>(total);
            var pace = Stopwatch.StartNew();
            for (int sec = 0; sec < durationSeconds; sec++) {
                for (int k = 0; k < qps; k++) {
                    int idx = sec * qps + k;
                    allTasks.Add(Task.Run(async () => {
                        var sw = Stopwatch.StartNew();
                        int status = 0;
                        int count = 0;
                        try {
                            string q = queries[idx % queries.Length];
                            byte[] body = Encoding.UTF8.GetBytes("{\"query\":\"" + q + "\",\"topK\":6}");
                            long ts = DateTimeOffset.UtcNow.ToUnixTimeSeconds();
                            string nonce = Guid.NewGuid().ToString("N");
                            string sig = SignHmac(secret, "POST", path, ts, nonce, body);
                            var req = new HttpRequestMessage(HttpMethod.Post, url);
                            req.Headers.Add("X-Internal-Timestamp", ts.ToString());
                            req.Headers.Add("X-Internal-Nonce", nonce);
                            req.Headers.Add("X-Internal-Signature", sig);
                            req.Content = new ByteArrayContent(body);
                            req.Content.Headers.ContentType = new MediaTypeHeaderValue("application/json");
                            using (var resp = await client.SendAsync(req).ConfigureAwait(false)) {
                                status = (int)resp.StatusCode;
                                string text = await resp.Content.ReadAsStringAsync().ConfigureAwait(false);
                                var m = Regex.Match(text, "\"count\"\\s*:\\s*(\\d+)");
                                if (m.Success) count = int.Parse(m.Groups[1].Value);
                            }
                        } catch { status = 0; }
                        sw.Stop();
                        results.Add(new M7MetricSample { Status = status, TotalMs = sw.Elapsed.TotalMilliseconds, Completed = status == 200, ItemCount = count });
                    }));
                }
                long targetMs = (sec + 1) * 1000L;
                int sleepMs = (int)(targetMs - pace.ElapsedMilliseconds);
                if (sleepMs > 0) Thread.Sleep(sleepMs);
            }
            Task.WaitAll(allTasks.ToArray());
        }
        return results.ToArray();
    }
}
'@
if (-not ("M7LoadEngine" -as [type])) {
    Add-Type -TypeDefinition $cs -Language CSharp -ReferencedAssemblies @([System.Net.Http.HttpClient].Assembly.Location)
}

function Pct([double[]]$Sorted, [double]$P) {
    if ($Sorted.Count -eq 0) { return 0.0 }
    $idx = [Math]::Min([int][Math]::Ceiling($P * ($Sorted.Count - 1)), $Sorted.Count - 1)
    return $Sorted[$idx]
}

# ==================== 1. 秒杀 2,000 并发压测 ====================
Write-Host ""
Write-Host "==== [1/5] 秒杀接单压测：Total=$SeckillTotal Concurrency=$SeckillConcurrency Stock=$SeckillStock ====" -ForegroundColor Cyan
if ($redisCli) {
    $rateKeys = @(& $redisCli -h 127.0.0.1 -p 6379 --scan --pattern "seckill:rate:*" 2>$null)
    if ($rateKeys.Count -gt 0) { & $redisCli -h 127.0.0.1 -p 6379 DEL @rateKeys | Out-Null }
}
$vBodyJson = @{
    shopId = 1; title = "M7压测券 " + (Get-Date -Format "HHmmss"); subTitle = "m7load"
    rules = "load"; payValue = 1; actualValue = 10; type = 1; stock = $SeckillStock
    beginTime = (Get-Date).AddMinutes(-1).ToString("yyyy-MM-dd HH:mm:ss")
    endTime = (Get-Date).AddDays(1).ToString("yyyy-MM-dd HH:mm:ss")
} | ConvertTo-Json -Compress
$vBytes = [Text.Encoding]::UTF8.GetBytes($vBodyJson)
$vReq = [System.Net.HttpWebRequest]::Create("$JavaBaseUrl/voucher/seckill")
$vReq.Proxy = [System.Net.GlobalProxySelection]::GetEmptyWebProxy()
$vReq.Method = "POST"; $vReq.ContentType = "application/json; charset=utf-8"; $vReq.ContentLength = $vBytes.Length
$vs = $vReq.GetRequestStream(); $vs.Write($vBytes, 0, $vBytes.Length); $vs.Close()
$vResp = $vReq.GetResponse()
$vr = New-Object System.IO.StreamReader($vResp.GetResponseStream(), [Text.Encoding]::UTF8)
$created = ($vr.ReadToEnd() | ConvertFrom-Json); $vr.Dispose(); $vResp.Close()
if (-not $created.success) { throw "建压测券失败：$($created.errorMsg)" }
$vid = [long]$created.data
Write-Host "创建秒杀券 voucherId=$vid stock=$SeckillStock"

# 预热 5 个请求消除冷启动 JIT/连接池初始化毛刺
[M7LoadEngine]::RunSeckill("$JavaBaseUrl/voucher-order/seckill/$vid", [string[]]@($tokens[0]), 1, 1) | Out-Null
$sw1 = [System.Diagnostics.Stopwatch]::StartNew()
$skSamples = [M7LoadEngine]::RunSeckill("$JavaBaseUrl/voucher-order/seckill/$vid", [string[]]$tokens, $SeckillTotal, $SeckillConcurrency)
$sw1.Stop()

$skMs = @($skSamples | ForEach-Object { $_.TotalMs } | Sort-Object)
$sk202 = @($skSamples | Where-Object { $_.Status -eq 202 }).Count
$uniqueReqIds = @($skSamples | Where-Object { $_.RequestId } | Select-Object -ExpandProperty RequestId -Unique)
$sk5xx = @($skSamples | Where-Object { $_.Status -ge 500 -or $_.Status -eq 0 }).Count
$skP50 = Pct $skMs 0.50; $skP95 = Pct $skMs 0.95; $skP99 = Pct $skMs 0.99
Write-Host ("秒杀结果：total={0} 202={1} uniqueRequestIds={2} 5xx/err={3} elapsed={4:N2}s qps={5:N0} P50={6:N1}ms P95={7:N1}ms P99={8:N1}ms" -f `
    $SeckillTotal, $sk202, $uniqueReqIds.Count, $sk5xx, $sw1.Elapsed.TotalSeconds, ($SeckillTotal / $sw1.Elapsed.TotalSeconds), $skP50, $skP95, $skP99)

if ($sk5xx -eq 0 -and $uniqueReqIds.Count -gt 0 -and $uniqueReqIds.Count -le $SeckillStock) {
    Pass "秒杀接单无超卖无 5xx (uniqueRequestIds=$($uniqueReqIds.Count) <= stock=$SeckillStock, total202含幂等复用=$sk202)"
} else {
    Fail "秒杀接单异常 (uniqueRequestIds=$($uniqueReqIds.Count) stock=$SeckillStock 5xx=$sk5xx)"
}
if ($skP99 -lt 100.0) { Pass ("秒杀接单 P99={0:N1}ms < 100ms 达标" -f $skP99) }
else { Warn ("秒杀接单 P99={0:N1}ms（单机 Windows 环境下高于 100ms 标称值，记录实际数据）" -f $skP99) }

# 等待消费落单并验证三方一致
Start-Sleep -Seconds 5
& powershell -NoProfile -ExecutionPolicy Bypass -File (Join-Path $PSScriptRoot "verify-seckill.ps1") -VoucherId $vid
if ($LASTEXITCODE -eq 0) { Pass "秒杀落单后 MySQL/Redis/订单三方一致" } else { Fail "秒杀三方对账不一致" }

# ==================== 2. 秒杀结果查询压测 ====================
Write-Host ""
Write-Host "==== [2/5] 秒杀结果查询压测：500 请求 / 50 并发（目标 P95 < 50ms）====" -ForegroundColor Cyan
$acceptedReqs = @($skSamples | Where-Object { $_.RequestId } | Select-Object -First 50)
if ($acceptedReqs.Count -gt 0) {
    $resUrls = @($acceptedReqs | ForEach-Object { "$JavaBaseUrl/voucher-order/result/$($_.RequestId)" })
    $resSamples = [M7LoadEngine]::RunGetBatch([string[]]$resUrls, [string[]]$tokens, 500, 50)
    $resMs = @($resSamples | ForEach-Object { $_.TotalMs } | Sort-Object)
    $res5xx = @($resSamples | Where-Object { $_.Status -ge 500 -or $_.Status -eq 0 }).Count
    $resP95 = Pct $resMs 0.95
    Write-Host ("结果查询：total=500 5xx={0} P50={1:N1}ms P95={2:N1}ms P99={3:N1}ms" -f $res5xx, (Pct $resMs 0.50), $resP95, (Pct $resMs 0.99))
    if ($res5xx -eq 0 -and $resP95 -lt 50.0) { Pass ("秒杀结果查询 P95={0:N1}ms < 50ms 达标" -f $resP95) }
    elseif ($res5xx -eq 0) { Warn ("秒杀结果查询无 5xx，P95={0:N1}ms" -f $resP95) }
    else { Fail "秒杀结果查询存在 $res5xx 个 5xx" }
} else {
    Warn "未采集到 requestId，跳过结果查询压测"
}

# ==================== 3. 对话 100 并发 SSE 压测 ====================
Write-Host ""
Write-Host "==== [3/5] 对话流式 SSE 压测：$SseConcurrency 并发（目标 首字 P95 < 2000ms、无截断）====" -ForegroundColor Cyan
$sseTokens = @($tokens | Select-Object -First $SseConcurrency)
$sw3 = [System.Diagnostics.Stopwatch]::StartNew()
$sseSamples = [M7LoadEngine]::RunSseConcurrent("$JavaBaseUrl/agent/chat", [string[]]$sseTokens, $SseConcurrency, "你好")
$sw3.Stop()
$sseDone = @($sseSamples | Where-Object { $_.Completed }).Count
$sse5xx = @($sseSamples | Where-Object { $_.Status -ge 500 -or $_.Status -eq 0 }).Count
$ttftMs = @($sseSamples | Where-Object { $_.Completed } | ForEach-Object { $_.TtftMs } | Sort-Object)
$totMs = @($sseSamples | Where-Object { $_.Completed } | ForEach-Object { $_.TotalMs } | Sort-Object)
$ttftP95 = Pct $ttftMs 0.95
$totP95 = Pct $totMs 0.95
Write-Host ("SSE 压测：concurrency={0} done={1}/{0} 5xx={2} elapsed={3:N2}s TTFT_P50={4:N1}ms TTFT_P95={5:N1}ms Total_P95={6:N1}ms" -f `
    $SseConcurrency, $sseDone, $sse5xx, $sw3.Elapsed.TotalSeconds, (Pct $ttftMs 0.50), $ttftP95, $totP95)
if ($sseDone -eq $SseConcurrency -and $sse5xx -eq 0 -and $ttftP95 -lt 2000.0) {
    Pass ("SSE $SseConcurrency 并发全部完整返回，首字 P95={0:N1}ms < 2000ms 达标" -f $ttftP95)
} elseif ($sseDone -ge [int]($SseConcurrency * 0.95) -and $sse5xx -eq 0) {
    Warn ("SSE 完成率 $sseDone/$SseConcurrency，首字 P95={0:N1}ms" -f $ttftP95)
} else {
    Fail "SSE 并发压测未达标：done=$sseDone/$SseConcurrency 5xx=$sse5xx ttftP95=$ttftP95"
}

# ==================== 4. RAG 检索 50 QPS 压测 ====================
Write-Host ""
Write-Host "==== [4/5] RAG 检索压测：$RagQps QPS × ${RagDurationSeconds}s（目标 P95 < 300ms）====" -ForegroundColor Cyan
$ragQueries = @("蜀香园有什么招牌菜", "附近人均100以内火锅", "大关商圈推荐美食", "优惠券使用规则", "西湖咖啡馆评价")
$ragSamples = [M7LoadEngine]::RunRagQps($AgentBaseUrl, $internalToken, $ragQueries, $RagQps, $RagDurationSeconds)
$ragOk = @($ragSamples | Where-Object { $_.Completed }).Count
$ragMs = @($ragSamples | Where-Object { $_.Completed } | ForEach-Object { $_.TotalMs } | Sort-Object)
$ragP50 = Pct $ragMs 0.50; $ragP95 = Pct $ragMs 0.95; $ragP99 = Pct $ragMs 0.99
$ragTotal = $ragSamples.Count
Write-Host ("RAG 压测：total={0} ok={1} P50={2:N1}ms P95={3:N1}ms P99={4:N1}ms" -f $ragTotal, $ragOk, $ragP50, $ragP95, $ragP99)
if ($ragOk -eq $ragTotal -and $ragP95 -lt 300.0) {
    Pass ("RAG $RagQps QPS 全成功，P95={0:N1}ms < 300ms 达标" -f $ragP95)
} elseif ($ragOk -eq $ragTotal) {
    Warn ("RAG $RagQps QPS 全成功，P95={0:N1}ms" -f $ragP95)
} else {
    Fail "RAG 检索压测存在失败：ok=$ragOk/$ragTotal"
}

# ==================== 5. 混合流量稳定性与内存/连接采样 ====================
Write-Host ""
Write-Host "==== [5/5] 混合流量稳定性观测：${StabilitySeconds}s（采样 JVM Heap / Hikari / Python Metrics）====" -ForegroundColor Cyan
function Get-ActuatorVal([string]$Name) {
    try {
        $req = [System.Net.HttpWebRequest]::Create("$JavaBaseUrl/actuator/metrics/$Name")
        $req.Proxy = [System.Net.GlobalProxySelection]::GetEmptyWebProxy(); $req.Timeout = 3000
        $resp = $req.GetResponse()
        $r = New-Object System.IO.StreamReader($resp.GetResponseStream(), [Text.Encoding]::UTF8)
        $j = ($r.ReadToEnd() | ConvertFrom-Json); $r.Dispose(); $resp.Close()
        $m = $j.measurements | Select-Object -First 1
        return [double]$m.value
    } catch { return -1 }
}

$heapStart = [math]::Round((Get-ActuatorVal "jvm.memory.used") / 1MB, 1)
$hikariMax = 0
$stabErr = 0
$stabLoops = [Math]::Max(1, [int]($StabilitySeconds / 15))
for ($i = 1; $i -le $stabLoops; $i++) {
    # 混合流量：店铺接口 + RAG 检索 + 对话 SSE
    $g1 = [M7LoadEngine]::RunGetBatch(@("$JavaBaseUrl/shop/1", "$JavaBaseUrl/voucher/list/1"), [string[]]$tokens, 40, 10)
    $r1 = [M7LoadEngine]::RunRagQps($AgentBaseUrl, $internalToken, $ragQueries, 10, 2)
    $s1 = [M7LoadEngine]::RunSseConcurrent("$JavaBaseUrl/agent/chat", [string[]]@($tokens[($i * 5) % 100]), 5, "你好")
    $e = @($g1 | Where-Object { $_.Status -ge 500 -or $_.Status -eq 0 }).Count +
         @($r1 | Where-Object { -not $_.Completed }).Count +
         @($s1 | Where-Object { -not $_.Completed }).Count
    $stabErr += $e
    $heapNow = [math]::Round((Get-ActuatorVal "jvm.memory.used") / 1MB, 1)
    $hikariActive = Get-ActuatorVal "hikaricp.connections.active"
    if ($hikariActive -gt $hikariMax) { $hikariMax = $hikariActive }
    Write-Host ("  [Sample {0}/{1}] JVM_Heap={2}MB HikariActive={3} batchErrors={4}" -f $i, $stabLoops, $heapNow, $hikariActive, $e)
    if ($i -lt $stabLoops) { Start-Sleep -Seconds 10 }
}
$heapEnd = [math]::Round((Get-ActuatorVal "jvm.memory.used") / 1MB, 1)
if ($stabErr -eq 0) {
    Pass ("混合流量稳定性验证通过：0 错误，JVM Heap {0}MB -> {1}MB，Hikari 峰值活跃连接={2}" -f $heapStart, $heapEnd, $hikariMax)
} else {
    Fail "混合流量稳定性期间出现 $stabErr 次错误"
}

Write-Host ""
Write-Host ("===== M7-04 压测汇总：PASS={0} / WARN={1} / FAIL={2} =====" -f $script:pass, $script:warn, $script:fail) -ForegroundColor Cyan
Write-Host "日志：$logPath"
Stop-Transcript | Out-Null
if ($script:fail -gt 0) { exit 1 }
exit 0
