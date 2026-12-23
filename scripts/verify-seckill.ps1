<#
  秒杀一致性核对（M2-13）
  核对：重复活跃订单、MySQL 库存 vs 有效订单、Redis 库存 vs MySQL、Redis 去重集合大小。

  用法：
    powershell -ExecutionPolicy Bypass -File .\scripts\verify-seckill.ps1 -VoucherId 1
    powershell -ExecutionPolicy Bypass -File .\scripts\verify-seckill.ps1 -VoucherId 1 -SkipRedis
#>
param(
    [Parameter(Mandatory = $true)][long]$VoucherId,
    [switch]$SkipRedis
)

$ErrorActionPreference = "Stop"
$script:fail = 0

function Fail([string]$Message) {
    Write-Host "[FAIL] $Message" -ForegroundColor Red
    $script:fail++
}
function Pass([string]$Message) {
    Write-Host "[PASS] $Message" -ForegroundColor Green
}
function Warn([string]$Message) {
    Write-Host "[WARN] $Message" -ForegroundColor Yellow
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
    $candidates = @(
        "C:\Program Files\MySQL\MySQL Server 8.0\bin\mysql.exe",
        "C:\Program Files\MySQL\MySQL Server 5.7\bin\mysql.exe"
    )
    foreach ($c in $candidates) { if (Test-Path $c) { return $c } }
    return $null
}

$mysql = Resolve-Mysql
if (-not $mysql) { throw "未找到 mysql.exe，请把 MySQL bin 加入 PATH 或确认安装路径" }
$envInfo = Read-EnvFile
$env:MYSQL_PWD = $envInfo.DB_PASSWORD

function Query([string]$Sql) {
    $output = & $mysql --host=127.0.0.1 --user=$($envInfo.DB_USER) --database=hmpd --skip-column-names --batch -e $Sql 2>&1
    if ($LASTEXITCODE -ne 0) { throw "SQL 执行失败：$output" }
    return ($output | Out-String).Trim()
}

Write-Host "== 秒杀一致性核对 voucherId=$VoucherId ==" -ForegroundColor Cyan

$duplicate = [int](Query "SELECT COUNT(1) FROM (SELECT user_id, voucher_id FROM tb_voucher_order WHERE status IN (1,2,3) GROUP BY user_id, voucher_id HAVING COUNT(1) > 1) t;")
if ($duplicate -eq 0) { Pass "无重复活跃订单" } else { Fail "存在 $duplicate 组重复活跃订单" }

$stockRow = Query "SELECT stock, initial_stock FROM tb_seckill_voucher WHERE voucher_id = $VoucherId;"
if (-not $stockRow) { Fail "秒杀活动不存在：$VoucherId"; exit 1 }
$parts = $stockRow -split "`t"
$mysqlStock = [int]$parts[0]
$initialStock = [int]$parts[1]
$activeOrders = [int](Query "SELECT COUNT(1) FROM tb_voucher_order WHERE voucher_id = $VoucherId AND status IN (1,2,3);")

Write-Host "   MySQL: stock=$mysqlStock initial=$initialStock activeOrders=$activeOrders"

if ($activeOrders -gt $initialStock) {
    Fail "超卖：有效订单 $activeOrders > 初始库存 $initialStock"
} elseif ($mysqlStock -ne ($initialStock - $activeOrders)) {
    Fail "MySQL 库存与订单不一致：stock=$mysqlStock, initial-orders=$($initialStock - $activeOrders)"
} else {
    Pass "MySQL 库存与有效订单一致"
}

$pending = [int](Query "SELECT COUNT(1) FROM tb_seckill_request WHERE voucher_id = $VoucherId AND status IN (0,4);")
Write-Host "   请求状态：排队/发送未知=$pending"
Query "SELECT status, COUNT(1) FROM tb_seckill_request WHERE voucher_id = $VoucherId GROUP BY status;" |
    ForEach-Object { if ($_) { Write-Host "   request status: $_" } }

if ($SkipRedis) {
    Warn "已跳过 Redis 检查（-SkipRedis），G2 签字时不能省略"
} else {
    $redisCli = (Get-Command redis-cli -ErrorAction SilentlyContinue).Source
    if (-not $redisCli) {
        $candidates = @("C:\Program Files\Redis\redis-cli.exe", "C:\Program Files\Redis\redis-cli")
        foreach ($c in $candidates) { if (Test-Path $c) { $redisCli = $c; break } }
    }
    if (-not $redisCli) {
        Fail "未找到 redis-cli，无法核对 Redis 库存；安装 Redis 客户端或显式 -SkipRedis（不作为 G2 证据）"
    } else {
        $redisStockRaw = (& $redisCli -h 127.0.0.1 -p 6379 GET "seckill:stock:$VoucherId" 2>&1 | Out-String).Trim()
        $redisSetSize = (& $redisCli -h 127.0.0.1 -p 6379 SCARD "seckill:user:$VoucherId" 2>&1 | Out-String).Trim()
        Write-Host "   Redis: stock=$redisStockRaw dedupSet=$redisSetSize"
        if ($redisStockRaw -eq "" -or $redisStockRaw -eq "(nil)") {
            Fail "Redis 库存 key 不存在：seckill:stock:$VoucherId"
        } else {
            $redisStock = [int]$redisStockRaw
            if ($redisStock -eq $mysqlStock) {
                Pass "Redis 库存与 MySQL 一致"
            } else {
                Fail "Redis 库存与 MySQL 不一致：redis=$redisStock mysql=$mysqlStock"
            }
            if ([int]$redisSetSize -eq $activeOrders) {
                Pass "Redis 去重集合与有效订单数一致"
            } else {
                Warn "Redis 去重集合=$redisSetSize，有效订单=$activeOrders（若有排队请求，可能暂时不等）"
            }
        }
    }
}

Write-Host ""
if ($script:fail -gt 0) {
    Write-Host "秒杀一致性核对未通过：$($script:fail) 项失败" -ForegroundColor Red
    exit 1
}
Write-Host "===== 秒杀一致性核对通过 =====" -ForegroundColor Green
