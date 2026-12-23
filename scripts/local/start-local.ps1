<#
  城觅本机启动脚本：Java 和 Python 在 Windows，Redis / RocketMQ / Qdrant 在 Linux 虚拟机
  前提：Windows 上 MySQL 已启动并导入过 init-db.sql；虚拟机里已执行 start-vm-infra.sh

  powershell -ExecutionPolicy Bypass -File .\scripts\local\start-local.ps1                 启动
  powershell -ExecutionPolicy Bypass -File .\scripts\local\start-local.ps1 -SkipBuild      Java 代码没改时，跳过编译
  powershell -ExecutionPolicy Bypass -File .\scripts\local\start-local.ps1 -RebuildIndex   店铺或评价数据变了，重建向量索引
  powershell -ExecutionPolicy Bypass -File .\scripts\local\start-local.ps1 -Stop           停止 Java 和 Python
  虚拟机 IP 变了就加 -VmIp 新地址，并在虚拟机里重新执行 start-vm-infra.sh
#>
param(
    [string]$VmIp = "192.168.100.128",
    [switch]$SkipBuild,
    [switch]$RebuildIndex,
    [switch]$Stop
)

$Root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
Set-Location $Root
$HomeDir = Join-Path $env:USERPROFILE ".hmdp"
$KeyDir = Join-Path $HomeDir "keys"
$UploadDir = Join-Path $HomeDir "uploads"
$TokenFile = Join-Path $HomeDir "hmdp.env"
$LogDir = Join-Path $Root "target\logs"
$Python = Join-Path $Root "agent\.venv\Scripts\python.exe"

function Fail([string]$Message) {
    Write-Host "[失败] $Message" -ForegroundColor Red
    exit 1
}

function Test-Port([string]$HostName, [int]$Port) {
    $client = New-Object System.Net.Sockets.TcpClient
    try {
        $task = $client.BeginConnect($HostName, $Port, $null, $null)
        return ($task.AsyncWaitHandle.WaitOne(1500) -and $client.Connected)
    }
    catch { return $false }
    finally { $client.Close() }
}

# 只结束本项目自己的进程；端口被别的程序占用时停下来提示
function Stop-Ours([int]$Port, [string]$Marker) {
    $owners = @(Get-NetTCPConnection -State Listen -LocalPort $Port -ErrorAction SilentlyContinue |
        Select-Object -ExpandProperty OwningProcess -Unique)
    foreach ($id in $owners) {
        $process = Get-CimInstance Win32_Process -Filter "ProcessId=$id" -ErrorAction SilentlyContinue
        if ($process -and $process.CommandLine -like "*$Marker*") {
            Stop-Process -Id $id -Force
            Write-Host "   已停止端口 $Port 上的旧进程"
            Start-Sleep -Seconds 2
        }
        else { Fail "端口 $Port 被其他程序占用（PID=$id，$($process.Name)），请先关掉它" }
    }
}

function Wait-Healthy([string]$Url, [int]$Seconds, $Process) {
    for ($i = 0; $i -lt $Seconds; $i++) {
        Start-Sleep -Seconds 1
        try {
            if ((Invoke-WebRequest -Uri $Url -UseBasicParsing -TimeoutSec 3).StatusCode -eq 200) { return $true }
        }
        catch { }
        if ($Process.HasExited) { return $false }
    }
    return $false
}

function Show-Log([string[]]$Files) {
    foreach ($file in $Files) {
        if (Test-Path $file) {
            Write-Host "---- $file 最后 40 行 ----" -ForegroundColor Yellow
            Get-Content $file -Tail 40 -Encoding UTF8
        }
    }
}

# Java 与 Python 互相验签、管理接口都要用的随机令牌，只存在用户目录，不进仓库
function Get-Token([string]$Name) {
    if (Test-Path $TokenFile) {
        foreach ($line in Get-Content $TokenFile -Encoding UTF8) {
            if ($line -match "^\s*$Name\s*=\s*(\S+)") { return $matches[1] }
        }
    }
    $value = [guid]::NewGuid().ToString("N") + [guid]::NewGuid().ToString("N")
    [System.IO.File]::AppendAllText($TokenFile, "$Name=$value`r`n")
    return $value
}

if ($Stop) {
    Stop-Ours 8081 "hm-dianping"
    Stop-Ours 8090 "app.main:app"
    Write-Host "Java 和 Python 已停止；虚拟机里的容器和 MySQL 不受影响" -ForegroundColor Green
    exit 0
}

Write-Host "== 1/6 检查环境 ==" -ForegroundColor Cyan
foreach ($command in "java", "mvn", "mysql") {
    if (-not (Get-Command $command -ErrorAction SilentlyContinue)) { Fail "找不到 $command 命令" }
}
if (-not (Test-Path $Python)) { Fail "找不到 agent\.venv，请先创建 Python 虚拟环境" }
$agentEnv = Join-Path $Root "agent\.env"
foreach ($envPath in @($TokenFile, $agentEnv)) {
    if (-not (Test-Path $envPath)) { continue }
    foreach ($line in Get-Content $envPath -Encoding UTF8) {
        $trimmed = $line.Trim().TrimStart([char]0xFEFF)
        if (-not $trimmed -or $trimmed.StartsWith("#")) { continue }
        $idx = $trimmed.IndexOf("=")
        if ($idx -lt 1) { continue }
        $k = $trimmed.Substring(0, $idx).Trim()
        $v = $trimmed.Substring($idx + 1).Trim()
        if ($v -and -not [Environment]::GetEnvironmentVariable($k, "Process")) {
            [Environment]::SetEnvironmentVariable($k, $v, "Process")
        }
    }
}
if (-not $env:DEEPSEEK_API_KEY -and ($env:LLM_MODE -ne "mock")) {
    Fail "缺少 DEEPSEEK_API_KEY：请配置到 $TokenFile（或设置 LLM_MODE=mock 离线启动）"
}
$services = [ordered]@{ "Redis" = 6380; "RocketMQ NameServer" = 9876; "RocketMQ Broker" = 10911; "Qdrant" = 6333 }
foreach ($name in $services.Keys) {
    if (-not (Test-Port $VmIp $services[$name])) {
        Fail "连不上虚拟机的 $name（${VmIp}:$($services[$name])）。检查虚拟机是否开机、IP 是否变了、容器是否在运行"
    }
    Write-Host "   $name 可连接"
}
if (-not (Test-Port "127.0.0.1" 3306)) { Fail "本机 MySQL 没有启动" }

Write-Host "== 2/6 MySQL 密码 ==" -ForegroundColor Cyan
if (-not $env:DB_PASSWORD) {
    $secure = Read-Host "   请输入 MySQL root 密码（只在本次使用，不保存）" -AsSecureString
    $env:DB_PASSWORD = (New-Object System.Net.NetworkCredential("", $secure)).Password
}
$env:MYSQL_PWD = $env:DB_PASSWORD
$tables = & mysql -uroot -N -B hmpd -e "select count(*) from information_schema.tables where table_schema='hmpd'"
$mysqlExit = $LASTEXITCODE
Remove-Item Env:MYSQL_PWD
if ($mysqlExit -ne 0) { $env:DB_PASSWORD = $null; Fail "MySQL 登录失败，或没有 hmpd 库" }
Write-Host "   hmpd 库连接成功，现有 $tables 张表"

New-Item -ItemType Directory -Force -Path $KeyDir, $UploadDir, $LogDir | Out-Null
$env:DB_URL = "jdbc:mysql://127.0.0.1:3306/hmpd?useSSL=false&serverTimezone=Asia/Shanghai&allowPublicKeyRetrieval=true&characterEncoding=utf8"
$env:REDIS_HOST = $VmIp
$env:REDIS_PORT = "6380"
$env:ROCKETMQ_NAME_SERVER = "${VmIp}:9876"
$env:IMAGE_UPLOAD_DIR = $UploadDir
$env:AGENT_BASE_URL = "http://127.0.0.1:8090"
$env:AGENT_INTERNAL_TOKEN = Get-Token "AGENT_INTERNAL_TOKEN"
$env:ADMIN_TOKEN = Get-Token "ADMIN_TOKEN"
$env:JAVA_BASE_URL = "http://127.0.0.1:8081"
$env:QDRANT_URL = "http://${VmIp}:6333"
$env:QDRANT_MODE = "remote"
$env:LLM_MODE = "real"
$env:PYTHONUTF8 = "1"
# 避免 Windows 系统代理把发往虚拟机和本机的请求也转走
$env:NO_PROXY = "127.0.0.1,localhost,$VmIp"

Stop-Ours 8081 "hm-dianping"
Stop-Ours 8090 "app.main:app"

Write-Host "== 3/6 编译 Java ==" -ForegroundColor Cyan
$findJar = { Get-ChildItem (Join-Path $Root "target") -Filter "hm-dianping-*.jar" -ErrorAction SilentlyContinue | Select-Object -First 1 }
if ($SkipBuild -and (& $findJar)) { Write-Host "   已跳过" }
else {
    & mvn -q -DskipTests package
    if ($LASTEXITCODE -ne 0) { Fail "编译失败，请看上面的报错" }
}
$jar = & $findJar
if (-not $jar) { Fail "target 目录里没有 hm-dianping 的 jar" }
if (-not (Test-Path (Join-Path $KeyDir "agent_delegation_private.pem"))) {
    & java -cp (Join-Path $Root "target\classes") com.hmdp.tools.KeyGen $KeyDir all
    if ($LASTEXITCODE -ne 0) { Fail "生成密钥失败" }
}

Write-Host "== 4/6 启动 Java（首次会自动建表）==" -ForegroundColor Cyan
$javaOut = Join-Path $LogDir "java-out.log"
$javaErr = Join-Path $LogDir "java-err.log"
$java = Start-Process java -PassThru -WindowStyle Hidden -WorkingDirectory $Root `
    -RedirectStandardOutput $javaOut -RedirectStandardError $javaErr -ArgumentList @(
        "--add-opens", "java.base/java.lang=ALL-UNNAMED",
        "--add-opens", "java.base/java.util=ALL-UNNAMED",
        "--add-opens", "java.base/java.lang.reflect=ALL-UNNAMED",
        "--add-opens", "java.base/java.io=ALL-UNNAMED",
        "-Xmx512m", "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8",
        "-jar", "target\$($jar.Name)")
if (-not (Wait-Healthy "http://127.0.0.1:8081/actuator/health" 120 $java)) {
    Show-Log $javaOut, $javaErr
    Fail "Java 启动失败，请查看上方日志排查原因"
}
Write-Host "   Java 已启动" -ForegroundColor Green

Write-Host "== 5/6 启动 Python Agent ==" -ForegroundColor Cyan
$agentOut = Join-Path $LogDir "agent-out.log"
$agentErr = Join-Path $LogDir "agent-err.log"
$agent = Start-Process $Python -PassThru -WindowStyle Hidden -WorkingDirectory (Join-Path $Root "agent") `
    -RedirectStandardOutput $agentOut -RedirectStandardError $agentErr -ArgumentList @(
        "-m", "uvicorn", "app.main:app", "--host", "127.0.0.1", "--port", "8090")
if (-not (Wait-Healthy "http://127.0.0.1:8090/health" 60 $agent)) {
    Show-Log $agentOut, $agentErr
    Fail "Python Agent 启动失败，请查看上方日志排查原因"
}
Write-Host "   Python Agent 已启动" -ForegroundColor Green

Write-Host "== 6/6 向量索引 ==" -ForegroundColor Cyan
# Python 启动时会先建一个空集合，所以要看里面有几条数据，不能只看集合在不在
$points = 0
try {
    $points = (Invoke-RestMethod -Method Post -Uri "$env:QDRANT_URL/collections/hmdp_knowledge_current/points/count" `
        -ContentType "application/json" -Body '{"exact":true}' -TimeoutSec 5).result.count
}
catch { }
if ($RebuildIndex -or $points -eq 0) {
    Write-Host "   正在把店铺、探店、评价、规则写入向量库 ..."
    try {
        $result = Invoke-RestMethod -Method Post -Uri "http://127.0.0.1:8081/admin/agent/rag/rebuild" `
            -Headers @{ "X-Admin-Token" = $env:ADMIN_TOKEN } -TimeoutSec 180
        if ($result.success) { Write-Host "   完成：$($result.data.documents) 篇文档，$($result.data.points) 个向量" -ForegroundColor Green }
        else { Write-Host "   [注意] 建索引失败：$($result.errorMsg)" -ForegroundColor Yellow; Show-Log $agentErr }
    }
    catch { Write-Host "   [注意] 建索引失败：$($_.Exception.Message)" -ForegroundColor Yellow; Show-Log $agentOut, $agentErr }
}
else { Write-Host "   已有 $points 条数据，跳过（数据变了就加 -RebuildIndex）" }

Write-Host ""
Write-Host "===== 后端已就绪 =====" -ForegroundColor Green
Write-Host "  查一家店：http://127.0.0.1:8081/shop/1   （浏览器打开能看到 103茶餐厅）"
Write-Host "  日志目录：$LogDir"
Write-Host "  停止：powershell -ExecutionPolicy Bypass -File .\scripts\local\start-local.ps1 -Stop"
