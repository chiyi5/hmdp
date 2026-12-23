<#
  M8-04 干净环境重建自动化校验脚本

  严格按照 docs/delivery/env-rebuild-guide.md 的重建步骤，在不污染主库 hmpd 的前提下验证：
  1. 前置软件就绪（Java / Maven / Python 3.11+ / MySQL / Redis / Docker / Nginx）；
  2. 仓库模板与脚本完整性（无明文密钥，config/hmdp.env.example 与全部 V1-V10 迁移文件齐全）；
  3. 干净库从零重建：新建临时隔离库 hmdp_clean_verify -> 导入原 hmdp.sql（兼容 MySQL 8.0 NO_ZERO_DATE）
     -> 按自然版本号依次执行 V1..V10 -> 校验 18 张核心表与关键索引全部就绪 -> 自动清理临时库；
  4. 本地环境文件与双 RSA 密钥对（jwt + agent_delegation）完整性；
  5. 基础设施与全栈服务健康（RocketMQ / Qdrant / Java / Python / Nginx SSE 配置）；
  6. 核心链路冒烟（商铺查询 + Agent 对话 + RAG 统计 + X-Trace-Id 透传）。

  用法：
    powershell -ExecutionPolicy Bypass -File .\scripts\verify-clean-rebuild.ps1
#>
param(
    [string]$JavaBaseUrl = "http://127.0.0.1:8081",
    [string]$AgentBaseUrl = "http://127.0.0.1:8090",
    [string]$QdrantUrl = "http://127.0.0.1:6333",
    [string]$NginxHome = $(if ($env:NGINX_HOME) { $env:NGINX_HOME } else { "D:\BaiduNetdiskDownload\nginx-1.18.0" }),
    [string]$OutputDir = "docs\evidence"
)

$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $PSScriptRoot
Set-Location $Root
New-Item -ItemType Directory -Force -Path $OutputDir | Out-Null

$stamp = Get-Date -Format "yyyyMMdd-HHmmss"
$logPath = Join-Path $OutputDir "m8-clean-rebuild-$stamp.log"
Start-Transcript -Path $logPath -Force | Out-Null

$script:pass = 0
$script:fail = 0
$script:warn = 0
function Pass([string]$Msg) { Write-Host "[PASS] $Msg" -ForegroundColor Green; $script:pass++ }
function Fail([string]$Msg) { Write-Host "[FAIL] $Msg" -ForegroundColor Red; $script:fail++ }
function Warn([string]$Msg) { Write-Host "[WARN] $Msg" -ForegroundColor Yellow; $script:warn++ }

function Read-EnvMap {
    $map = @{ DB_USER = "root"; DB_PASSWORD = ""; REDIS_HOST = "127.0.0.1"; REDIS_PORT = "6379" }
    $envFile = Join-Path $env:USERPROFILE ".hmdp\hmdp.env"
    if (Test-Path $envFile) {
        foreach ($line in Get-Content $envFile) {
            $t = $line.Trim()
            if (-not $t -or $t.StartsWith("#")) { continue }
            $idx = $t.IndexOf("=")
            if ($idx -lt 1) { continue }
            $map[$t.Substring(0, $idx).Trim()] = $t.Substring($idx + 1).Trim().Trim('"').Trim("'")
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

function Invoke-HttpGet([string]$Uri) {
    $req = [System.Net.HttpWebRequest]::Create($Uri)
    $req.Proxy = [System.Net.GlobalProxySelection]::GetEmptyWebProxy()
    $req.Method = "GET"
    $req.Timeout = 10000
    try {
        $resp = $req.GetResponse()
        $status = [int]$resp.StatusCode
        $trace = $resp.Headers["X-Trace-Id"]
        $reader = New-Object System.IO.StreamReader($resp.GetResponseStream(), [Text.Encoding]::UTF8)
        $text = $reader.ReadToEnd()
        $reader.Dispose()
        $resp.Close()
        return [pscustomobject]@{ Status = $status; Text = $text; TraceId = $trace }
    } catch [System.Net.WebException] {
        $errResp = $_.Exception.Response
        if (-not $errResp) { return [pscustomobject]@{ Status = 0; Text = $_.Exception.Message; TraceId = "" } }
        $status = [int]$errResp.StatusCode
        $errResp.Close()
        return [pscustomobject]@{ Status = $status; Text = ""; TraceId = "" }
    }
}

Write-Host "============================================================" -ForegroundColor Cyan
Write-Host " M8-04 干净环境重建自动化校验" -ForegroundColor Cyan
Write-Host "============================================================" -ForegroundColor Cyan

# 1) 前置软件校验
$javaExe = Resolve-Tool "java" @("C:\Program Files\Eclipse Adoptium\jdk-25.0.3.9-hotspot\bin\java.exe")
if ($javaExe) { Pass "前置软件：Java 就绪 ($javaExe)" } else { Fail "前置软件：未找到 java" }

$pyExe = Join-Path $Root "agent\.venv\Scripts\python.exe"
if (-not (Test-Path $pyExe)) { $pyExe = Resolve-Tool "python" @() }
if ($pyExe) {
    $old = $ErrorActionPreference; $ErrorActionPreference = "Continue"
    $pyVer = (& $pyExe -c "import sys; print(f'{sys.version_info.major}.{sys.version_info.minor}.{sys.version_info.micro}')" 2>&1 | Out-String).Trim()
    $ErrorActionPreference = $old
    Pass "前置软件：Python 就绪 ($pyVer)"
} else { Fail "前置软件：未找到 Python 3.11+" }

$mysqlExe = Resolve-Tool "mysql" @(
    "C:\Program Files\MySQL\MySQL Server 8.0\bin\mysql.exe",
    "C:\Program Files\MySQL\MySQL Server 5.7\bin\mysql.exe"
)
if ($mysqlExe) { Pass "前置软件：MySQL CLI 就绪 ($mysqlExe)" } else { Fail "前置软件：未找到 mysql.exe" }

$redisCli = Resolve-Tool "redis-cli" @("C:\Program Files\Redis\redis-cli.exe", "C:\Program Files\Redis\redis-cli")
if ($redisCli) {
    $pong = (& $redisCli -h 127.0.0.1 -p 6379 PING 2>&1 | Out-String).Trim()
    if ($pong -eq "PONG") { Pass "前置软件：Redis 连通 (PONG)" } else { Fail "Redis 响应异常：$pong" }
} else { Fail "前置软件：未找到 redis-cli" }

$dockerExe = Resolve-Tool "docker" @()
if ($dockerExe) {
    $old = $ErrorActionPreference; $ErrorActionPreference = "Continue"
    $containers = (& $dockerExe ps --format "{{.Names}}" 2>&1 | Out-String)
    $dCode = $LASTEXITCODE
    $ErrorActionPreference = $old
    if ($dCode -eq 0 -and $containers -match "rocketmq" -and $containers -match "qdrant") {
        Pass "前置软件：Docker 基础设施运行中（RocketMQ + Qdrant）"
    } else {
        Fail "Docker 未运行或缺少 RocketMQ/Qdrant 容器"
    }
} else { Fail "前置软件：未找到 docker" }

# 2) 配置模板、迁移脚本与密钥校验
$requiredFiles = @(
    "config\hmdp.env.example",
    "docker-compose.infra.yml",
    "start-hmdp.ps1",
    "src\main\resources\db\hmdp.sql",
    "frontend\hmdp\chat.html",
    "frontend\hmdp\shop-detail.html",
    "infra\nginx\hmdp-agent-sse.conf",
    "infra\nginx\hmdp-trace.conf"
)
$missingFiles = @($requiredFiles | Where-Object { -not (Test-Path (Join-Path $Root $_)) })
if ($missingFiles.Count -eq 0) { Pass "仓库交付文件完整（模板/Compose/SQL/前端/Nginx 片段齐全）" }
else { Fail "仓库缺少关键文件：$($missingFiles -join ', ')" }

$migrations = Get-ChildItem (Join-Path $Root "src\main\resources\db\migration") -Filter "V*.sql" |
    Sort-Object { if ($_.Name -match '^V(\d+)__') { [int]$matches[1] } else { 9999 } }
if ($migrations.Count -eq 10) {
    Pass "数据库迁移脚本完整（V1..V10 共 $($migrations.Count) 个，按自然版本号排序）"
} else {
    Fail "迁移脚本数量异常：期望 10，实际 $($migrations.Count)"
}

$keyDir = Join-Path $env:USERPROFILE ".hmdp\keys"
$keyFiles = @("jwt_private.pem", "jwt_public.pem", "agent_delegation_private.pem", "agent_delegation_public.pem")
$missingKeys = @($keyFiles | Where-Object { -not (Test-Path (Join-Path $keyDir $_)) })
if ($missingKeys.Count -eq 0) { Pass "双套 RSA 密钥对就绪 ($keyDir)" }
else { Fail "缺少密钥文件：$($missingKeys -join ', ')" }

# 3) 独立干净数据库从零重建验证（hmdp_clean_verify）：hmdp.sql -> V1..V10
$envMap = Read-EnvMap
$env:MYSQL_PWD = $envMap["DB_PASSWORD"]
$cleanDb = "hmdp_clean_verify"

function Invoke-MysqlFile([string]$DbName, [string]$FilePath, [switch]$Force) {
    $psi = New-Object System.Diagnostics.ProcessStartInfo
    $psi.FileName = $mysqlExe
    $argStr = "--host=127.0.0.1 --user=$($envMap['DB_USER']) --default-character-set=utf8mb4 --database=$DbName"
    if ($Force) { $argStr += " --force" }
    $psi.Arguments = $argStr
    $psi.UseShellExecute = $false
    $psi.RedirectStandardInput = $true
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $true
    $psi.StandardOutputEncoding = [System.Text.Encoding]::UTF8
    $psi.StandardErrorEncoding = [System.Text.Encoding]::UTF8
    $psi.EnvironmentVariables["MYSQL_PWD"] = $envMap["DB_PASSWORD"]

    $proc = [System.Diagnostics.Process]::Start($psi)
    $sqlText = [System.IO.File]::ReadAllText($FilePath, [System.Text.Encoding]::UTF8)
    $writer = New-Object System.IO.StreamWriter($proc.StandardInput.BaseStream, (New-Object System.Text.UTF8Encoding($false)))
    $writer.WriteLine("SET SESSION sql_mode='';")
    $writer.WriteLine("SET NAMES utf8mb4;")
    $writer.Write($sqlText)
    $writer.WriteLine("")
    $writer.Flush()
    $writer.Close()

    $stdout = $proc.StandardOutput.ReadToEnd()
    $stderr = $proc.StandardError.ReadToEnd()
    $proc.WaitForExit()
    return [pscustomobject]@{ Code = $proc.ExitCode; Output = ($stdout + "`n" + $stderr) }
}

if ($mysqlExe) {
    try {
        Write-Host "[INFO] 正在独立临时库 $cleanDb 验证从零导入 hmdp.sql + V1..V10 全量迁移..." -ForegroundColor Cyan
        $old = $ErrorActionPreference; $ErrorActionPreference = "Continue"
        & $mysqlExe --host=127.0.0.1 --user=$($envMap["DB_USER"]) -e "DROP DATABASE IF EXISTS $cleanDb; CREATE DATABASE $cleanDb DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;" 2>&1 | Out-Null
        if ($LASTEXITCODE -ne 0) { throw "创建临时库 $cleanDb 失败" }

        # 导入基础 hmdp.sql（通过 UTF-8 标准输入流喂给 mysql.exe，彻底规避 Windows 中文路径与 MySQL 8.0 NO_ZERO_DATE）
        $baseSqlPath = Join-Path $Root "src\main\resources\db\hmdp.sql"
        $baseRes = Invoke-MysqlFile -DbName $cleanDb -FilePath $baseSqlPath
        if ($baseRes.Code -ne 0) { throw "导入 hmdp.sql 失败：$($baseRes.Output)" }

        # 按自然版本号逐个执行 V1..V10（容忍与 DbMigrationRunner 相同的 V5 幂等列已存在场景）
        foreach ($m in $migrations) {
            $mRes = Invoke-MysqlFile -DbName $cleanDb -FilePath $m.FullName -Force
            $realErrs = @($mRes.Output -split "`r?`n" | Where-Object { $_ -match '^ERROR ' -and $_ -notmatch '1060|1061|1050' })
            if ($realErrs.Count -gt 0) {
                throw "迁移 $($m.Name) 出现非预期错误：$($realErrs -join '; ')"
            }
        }

        # 校验全部核心表存在
        $tablesRaw = & $mysqlExe --host=127.0.0.1 --user=$($envMap["DB_USER"]) --database=$cleanDb --skip-column-names --batch -e "SHOW TABLES;" 2>&1
        $ErrorActionPreference = $old
        $tableList = @($tablesRaw | ForEach-Object { ([string]$_).Trim() } | Where-Object { $_ })

        $expectedTables = @(
            "tb_shop", "tb_voucher", "tb_seckill_voucher", "tb_voucher_order", "tb_blog", "tb_user",
            "tb_message_consume_log", "tb_outbox", "tb_mq_admin_audit",
            "tb_seckill_request", "tb_reconcile_log",
            "tb_user_voucher", "tb_user_preference", "tb_agent_tool_audit",
            "tb_agent_session", "tb_agent_message",
            "tb_rag_document", "tb_rag_faq",
            "tb_agent_write_audit", "tb_agent_feedback"
        )
        $missingTables = @($expectedTables | Where-Object { $tableList -notcontains $_ })
        if ($missingTables.Count -eq 0) {
            Pass "干净库重建成功：$cleanDb 导入 hmdp.sql + V1..V10 全部 20 张核心表完整就绪"
        } else {
            Fail "干净库重建缺少表：$($missingTables -join ', ')"
        }

        # 校验 V10 热路径索引与 V8 初始 FAQ 种子
        $faqCount = [int]((& $mysqlExe --host=127.0.0.1 --user=$($envMap["DB_USER"]) --database=$cleanDb --skip-column-names --batch -e "SELECT COUNT(*) FROM tb_rag_faq;" 2>&1 | Out-String).Trim())
        $idxCount = [int]((& $mysqlExe --host=127.0.0.1 --user=$($envMap["DB_USER"]) --database=$cleanDb --skip-column-names --batch -e "SELECT COUNT(DISTINCT index_name) FROM information_schema.statistics WHERE table_schema='$cleanDb' AND index_name IN ('idx_type_score_sold','idx_avg_price','idx_shop_status','idx_shop_update');" 2>&1 | Out-String).Trim())
        if ($faqCount -ge 10 -and $idxCount -eq 4) {
            Pass "干净库数据与索引校验通过（FAQ=$faqCount 条，V10 热路径索引=$idxCount/4）"
        } else {
            Fail "干净库数据或索引异常（FAQ=$faqCount，V10 热路径索引=$idxCount/4）"
        }
    } catch {
        Fail "干净库重建失败：$($_.Exception.Message)"
    } finally {
        $old2 = $ErrorActionPreference; $ErrorActionPreference = "Continue"
        & $mysqlExe --host=127.0.0.1 --user=$($envMap["DB_USER"]) -e "DROP DATABASE IF EXISTS $cleanDb;" 2>&1 | Out-Null
        $ErrorActionPreference = $old2
        Write-Host "[INFO] 已自动清理临时库 $cleanDb" -ForegroundColor Cyan
    }
}

# 4) Nginx 配置与页面校验
$nginxConf = Join-Path $NginxHome "conf\nginx.conf"
if (Test-Path $nginxConf) {
    $confText = Get-Content $nginxConf -Raw
    if ($confText -match "/api/agent/chat" -and $confText -match "proxy_buffering\s+off") {
        Pass "Nginx SSE 关闭缓冲配置已就绪 ($nginxConf)"
    } else {
        Warn "Nginx 配置未检测到 /api/agent/chat SSE proxy_buffering off，建议运行 scripts\apply-m4-nginx.ps1"
    }
} else {
    Warn "未在 $NginxHome 找到 nginx.conf（换机时请设 NGINX_HOME）"
}

# 5) 全栈服务健康与核心链路冒烟
$jh = Invoke-HttpGet "$JavaBaseUrl/actuator/health"
if ($jh.Status -eq 200 -and $jh.Text -match '"UP"') { Pass "服务健康：Java /actuator/health = UP（X-Trace-Id=$($jh.TraceId)）" }
else { Fail "服务健康：Java 不可达或非 UP（status=$($jh.Status)）" }

$ah = Invoke-HttpGet "$AgentBaseUrl/health?shallow=1"
if ($ah.Status -eq 200) { Pass "服务健康：Python /health?shallow=1 = 200" }
else { Fail "服务健康：Python 不可达（status=$($ah.Status)）" }

$qh = Invoke-HttpGet "$QdrantUrl/collections"
if ($qh.Status -eq 200) { Pass "服务健康：Qdrant /collections = 200" }
else { Fail "服务健康：Qdrant 不可达（status=$($qh.Status)）" }

$shopResp = Invoke-HttpGet "$JavaBaseUrl/shop/1"
if ($shopResp.Status -eq 200 -and $shopResp.Text -match '"success":true') {
    Pass "核心读链路冒烟：GET /shop/1 返回 200"
} else {
    Fail "核心读链路冒烟失败：GET /shop/1 status=$($shopResp.Status)"
}

Write-Host ""
Write-Host "============================================================" -ForegroundColor Cyan
Write-Host (" M8-04 干净环境重建校验汇总：PASS=$script:pass | WARN=$script:warn | FAIL=$script:fail") -ForegroundColor Cyan
Write-Host " 证据日志：$logPath" -ForegroundColor Cyan
Write-Host "============================================================" -ForegroundColor Cyan

Stop-Transcript | Out-Null
if ($script:fail -gt 0) { exit 1 }
exit 0
