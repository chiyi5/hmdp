<#
  M8-01 五分钟演示数据一键重置脚本

  功能（幂等、可重复执行）：
  1. 确保演示账号（默认 13800138800）已存在，清理该账号的历史会话/消息/偏好/领券/秒杀订单/请求/限流计数；
  2. 确保店铺 1（103茶餐厅）下存在：
     - 普通券（id=1，50元代金券，type=0，status=1）
     - 演示秒杀券（标题「城觅演示秒杀券」，type=1，status=1，活动窗当前有效，stock=initial_stock=$SeckillStock）
  3. 同步重置该秒杀券的 Redis 库存（seckill:stock:{id}）、清空去重集合（seckill:user:{id}）与请求映射（seckill:reqmap:*）；
  4. 检查 Qdrant 索引点数；若点数为 0 或指定 -RebuildRag，则自动触发一次全量重建，确保 RAG 问答有据可查。

  用法：
    powershell -ExecutionPolicy Bypass -File .\scripts\reset-demo.ps1
    powershell -ExecutionPolicy Bypass -File .\scripts\reset-demo.ps1 -DemoPhone 13800138800 -SeckillStock 50
    powershell -ExecutionPolicy Bypass -File .\scripts\reset-demo.ps1 -RebuildRag
#>
param(
    [string]$JavaBaseUrl = "http://127.0.0.1:8081",
    [string]$AgentBaseUrl = "http://127.0.0.1:8090",
    [string]$DemoPhone = "13800138800",
    [int]$SeckillStock = 50,
    [string]$AdminToken = $env:ADMIN_TOKEN,
    [switch]$RebuildRag,
    [switch]$Quiet
)

$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $PSScriptRoot
Set-Location $Root

function Info([string]$Msg) { if (-not $Quiet) { Write-Host "[INFO] $Msg" -ForegroundColor Cyan } }
function Ok([string]$Msg)   { Write-Host "[OK]   $Msg" -ForegroundColor Green }
function Warn([string]$Msg) { Write-Host "[WARN] $Msg" -ForegroundColor Yellow }

function Read-EnvMap {
    $map = @{
        DB_USER = "root"
        DB_PASSWORD = ""
        ADMIN_TOKEN = ""
        REDIS_HOST = "127.0.0.1"
        REDIS_PORT = "6379"
    }
    $envFile = Join-Path $env:USERPROFILE ".hmdp\hmdp.env"
    if (Test-Path $envFile) {
        foreach ($line in Get-Content $envFile) {
            $trimmed = $line.Trim()
            if (-not $trimmed -or $trimmed.StartsWith("#")) { continue }
            $idx = $trimmed.IndexOf("=")
            if ($idx -lt 1) { continue }
            $k = $trimmed.Substring(0, $idx).Trim()
            $v = $trimmed.Substring($idx + 1).Trim().Trim('"').Trim("'")
            $map[$k] = $v
        }
    }
    return $map
}

function Resolve-Tool([string]$Name, [string[]]$Candidates) {
    $cmd = Get-Command $Name -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    foreach ($c in $Candidates) { if (Test-Path $c) { return $c } }
    return $null
}

$envMap = Read-EnvMap
if (-not $AdminToken -and $envMap["ADMIN_TOKEN"]) { $AdminToken = $envMap["ADMIN_TOKEN"] }
$redisHost = $envMap["REDIS_HOST"]
$redisPort = $envMap["REDIS_PORT"]

$mysql = Resolve-Tool "mysql" @(
    "C:\Program Files\MySQL\MySQL Server 8.0\bin\mysql.exe",
    "C:\Program Files\MySQL\MySQL Server 5.7\bin\mysql.exe"
)
if (-not $mysql) { throw "未找到 mysql.exe，请将 MySQL bin 加入 PATH" }

$redisCli = Resolve-Tool "redis-cli" @(
    "C:\Program Files\Redis\redis-cli.exe",
    "C:\Program Files\Redis\redis-cli"
)
if (-not $redisCli) { throw "未找到 redis-cli.exe，请确认 Redis 客户端已安装" }

$env:MYSQL_PWD = $envMap["DB_PASSWORD"]

function Invoke-Sql([string]$Sql) {
    $old = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        $out = & $mysql --host=127.0.0.1 --user=$($envMap["DB_USER"]) --database=hmpd --default-character-set=utf8mb4 --skip-column-names --batch -e $Sql 2>&1
        $code = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $old
    }
    if ($code -ne 0) { throw "SQL 执行失败：$($out | Out-String)" }
    return ($out | Out-String).Trim()
}

function Invoke-Redis([string[]]$ArgsList) {
    $old = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        $out = & $redisCli -h $redisHost -p $redisPort @ArgsList 2>&1
        $code = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $old
    }
    if ($code -ne 0) { throw "redis-cli 失败：$($out | Out-String)" }
    return ($out | Out-String).Trim()
}

function Invoke-JsonUtf8([string]$Method, [string]$Uri, [hashtable]$Headers = @{}, [object]$BodyObj = $null, [int]$TimeoutMs = 30000) {
    $req = [System.Net.HttpWebRequest]::Create($Uri)
    $req.Proxy = [System.Net.GlobalProxySelection]::GetEmptyWebProxy()
    $req.Method = $Method
    $req.Timeout = $TimeoutMs
    $req.ReadWriteTimeout = $TimeoutMs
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

Info "开始重置 M8 五分钟演示环境（账号=$DemoPhone，秒杀库存=$SeckillStock）..."

# 1) 确保演示用户存在并获取 userId
$userIdRaw = Invoke-Sql "SELECT id FROM tb_user WHERE phone = '$DemoPhone' LIMIT 1;"
if (-not $userIdRaw) {
    Invoke-Sql "INSERT INTO tb_user (phone, password, nick_name, icon) VALUES ('$DemoPhone', '', '城觅演示用户', '');" | Out-Null
    $userIdRaw = Invoke-Sql "SELECT id FROM tb_user WHERE phone = '$DemoPhone' LIMIT 1;"
}
$demoUserId = [long]$userIdRaw
Ok "演示账号就绪：phone=$DemoPhone userId=$demoUserId"

# 2) 确保店铺 1 存在普通券（id=1）
$normalExists = Invoke-Sql "SELECT id FROM tb_voucher WHERE id = 1 LIMIT 1;"
if (-not $normalExists) {
    Invoke-Sql "INSERT INTO tb_voucher (id, shop_id, title, sub_title, rules, pay_value, actual_value, type, status) VALUES (1, 1, '50元代金券', '周一至周日均可使用', '全场通用\n无需预约\n仅限堂食', 4750, 5000, 0, 1);" | Out-Null
} else {
    Invoke-Sql "UPDATE tb_voucher SET shop_id = 1, type = 0, status = 1 WHERE id = 1;" | Out-Null
}
$normalVoucherId = 1

# 3) 确保店铺 1 存在演示秒杀券并重置库存与时间窗
$seckillIdRaw = Invoke-Sql "SELECT v.id FROM tb_voucher v JOIN tb_seckill_voucher sv ON sv.voucher_id = v.id WHERE v.shop_id = 1 AND v.type = 1 AND v.title = '城觅演示秒杀券' ORDER BY v.id DESC LIMIT 1;"
$beginStr = (Get-Date).AddHours(-1).ToString("yyyy-MM-dd HH:mm:ss")
$endStr   = (Get-Date).AddDays(7).ToString("yyyy-MM-dd HH:mm:ss")
if (-not $seckillIdRaw) {
    Invoke-Sql "INSERT INTO tb_voucher (shop_id, title, sub_title, rules, pay_value, actual_value, type, status) VALUES (1, '城觅演示秒杀券', '限量秒杀 · 一人一单 · 5分钟未付自动取消', '仅限堂食\n不可叠加使用\n演示专用秒杀券', 100, 10000, 1, 1);" | Out-Null
    $seckillIdRaw = Invoke-Sql "SELECT id FROM tb_voucher WHERE shop_id = 1 AND type = 1 AND title = '城觅演示秒杀券' ORDER BY id DESC LIMIT 1;"
    $seckillVoucherId = [long]$seckillIdRaw
    Invoke-Sql "INSERT INTO tb_seckill_voucher (voucher_id, stock, initial_stock, begin_time, end_time) VALUES ($seckillVoucherId, $SeckillStock, $SeckillStock, '$beginStr', '$endStr');" | Out-Null
} else {
    $seckillVoucherId = [long]$seckillIdRaw
    Invoke-Sql "UPDATE tb_voucher SET status = 1 WHERE id = $seckillVoucherId;" | Out-Null
    Invoke-Sql "UPDATE tb_seckill_voucher SET stock = $SeckillStock, initial_stock = $SeckillStock, begin_time = '$beginStr', end_time = '$endStr' WHERE voucher_id = $seckillVoucherId;" | Out-Null
}

# 4) 清理演示账号与演示秒杀券的历史业务记录（确保每次演示结果 100% 一致）
$sessionIdsRaw = Invoke-Sql "SELECT session_id FROM tb_agent_session WHERE user_id = $demoUserId;"
$sessionIds = @($sessionIdsRaw -split "`r?`n" | Where-Object { $_.Trim() -ne "" })

Invoke-Sql @"
DELETE FROM tb_user_voucher WHERE user_id = $demoUserId AND voucher_id = $normalVoucherId;
DELETE FROM tb_voucher_order WHERE voucher_id = $seckillVoucherId;
DELETE FROM tb_seckill_request WHERE voucher_id = $seckillVoucherId;
DELETE FROM tb_user_preference WHERE user_id = $demoUserId;
DELETE FROM tb_agent_feedback WHERE user_id = $demoUserId;
DELETE FROM tb_agent_message WHERE user_id = $demoUserId;
DELETE FROM tb_agent_session WHERE user_id = $demoUserId;
"@ | Out-Null

# 清理对应的 Redis 键（秒杀库存/去重/请求缓存/限流/画像/领券幂等/会话并发锁）
Invoke-Redis @("SET", "seckill:stock:$seckillVoucherId", "$SeckillStock", "EX", "172800") | Out-Null
Invoke-Redis @("DEL", "seckill:user:$seckillVoucherId") | Out-Null
Invoke-Redis @("DEL", "seckill:reqmap:${demoUserId}:${seckillVoucherId}") | Out-Null
Invoke-Redis @("DEL", "agent:profile:$demoUserId") | Out-Null
Invoke-Redis @("DEL", "seckill:rate:127.0.0.1", "seckill:rate:0:0:0:0:0:0:0:1") | Out-Null

# 清理该用户的限流与配额计数键（支持反复演练不触发 429）
foreach ($pattern in @("agent:chat:rate:${demoUserId}:*", "agent:quota:${demoUserId}:*", "seckill:compensated:*")) {
    $keysRaw = Invoke-Redis @("KEYS", $pattern)
    if ($keysRaw) {
        $keys = @($keysRaw -split "`r?`n" | Where-Object { $_.Trim() -ne "" })
        if ($keys.Count -gt 0) {
            Invoke-Redis (@("DEL") + $keys) | Out-Null
        }
    }
}
foreach ($sid in $sessionIds) {
    Invoke-Redis @("DEL", "agent:session:lock:$sid") | Out-Null
}

Ok "已重置普通券 id=$normalVoucherId、演示秒杀券 id=$seckillVoucherId（MySQL & Redis 库存=$SeckillStock）并清空演示账号历史状态"

# 5) 检查 Qdrant RAG 索引，为空或指定 -RebuildRag 时自动重建
$ragPoints = -1
$stats = Invoke-JsonUtf8 "GET" "$AgentBaseUrl/internal/rag/stats"
if ($stats.Status -eq 200 -and $stats.Json -and $stats.Json.data) {
    $ragPoints = [int]$stats.Json.data.points
    Info "当前 RAG 索引点数：$ragPoints（embedding=$($stats.Json.data.embedding.mode)）"
} else {
    Warn "无法访问 $AgentBaseUrl/internal/rag/stats（status=$($stats.Status)），跳过 RAG 检查"
}

if ($RebuildRag -or $ragPoints -eq 0) {
    if ($AdminToken) {
        Info "触发 RAG 全量重建，确保店铺/博客/FAQ 语料可检索..."
        $rb = Invoke-JsonUtf8 "POST" "$JavaBaseUrl/admin/agent/rag/rebuild" @{ "X-Admin-Token" = $AdminToken } $null 180000
        if ($rb.Status -eq 200 -and $rb.Json -and $rb.Json.success) {
            $ragPoints = [int]$rb.Json.data.points
            Ok "RAG 重建完成：collection=$($rb.Json.data.collection) points=$ragPoints"
        } else {
            Warn "RAG 重建返回异常：status=$($rb.Status) body=$($rb.Text)"
        }
    } else {
        Warn "RAG 点数为 0 且未配置 ADMIN_TOKEN，请配置 ADMIN_TOKEN 后运行 scripts\rebuild-rag.ps1"
    }
}

# 输出机器可读摘要（供 run-demo-m8.ps1 复用）
$result = [pscustomobject]@{
    demoPhone       = $DemoPhone
    demoUserId      = $demoUserId
    shopId          = 1
    normalVoucherId = $normalVoucherId
    seckillVoucherId = $seckillVoucherId
    seckillStock    = $SeckillStock
    ragPoints       = $ragPoints
}
Write-Host ("DEMO_STATE_JSON=" + ($result | ConvertTo-Json -Compress))
Ok "五分钟演示数据重置完成，可直接开始演示！"
