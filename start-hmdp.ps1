<#
  城觅(hm-dianping) 一键启动 v2
  顺序：基础设施(RocketMQ/Qdrant) → MySQL/Redis → 编译 → JWT 密钥 → Java → Python → Nginx → 健康检查

  用法：
    powershell -ExecutionPolicy Bypass -File .\start-hmdp.ps1              # 用已编译 class 启动
    powershell -ExecutionPolicy Bypass -File .\start-hmdp.ps1 -Rebuild     # 重新生成 classpath 并编译
    powershell -ExecutionPolicy Bypass -File .\start-hmdp.ps1 -SkipInfra   # 不拉起 Docker 基础设施
    powershell -ExecutionPolicy Bypass -File .\start-hmdp.ps1 -SkipPython  # 不启动 Agent
    powershell -ExecutionPolicy Bypass -File .\start-hmdp.ps1 -DbPassword "***"  # 首次非交互写入 DB 密码

  首次运行会自动创建 %USERPROFILE%\.hmdp\hmdp.env；未提供 -DbPassword 时会询问一次。

  备注：本机只有 JDK 25，IDEA/Maven 的 Lombok 注解处理在 JDK 25 下不可用，
        因此这里仍用 javac + 离线 classpath 编译；依赖清单在 target\run-classpath.txt，
        新增 Maven 依赖后必须用 -Rebuild 重新生成。
#>
param(
    [switch]$Rebuild,
    [switch]$SkipInfra,
    [switch]$SkipPython,
    [switch]$SkipNginx,
    [int]$JavaPort = 8081,
    [int]$AgentPort = 8090,
    [string]$DbPassword
)

$ErrorActionPreference = "Stop"
$Proj    = Split-Path -Parent $MyInvocation.MyCommand.Definition
$HomeDir = Join-Path $env:USERPROFILE ".hmdp"
$EnvFile = Join-Path $HomeDir "hmdp.env"
$KeyDir  = Join-Path $HomeDir "keys"

function Resolve-NginxHome {
    if ($env:NGINX_HOME -and (Test-Path (Join-Path $env:NGINX_HOME "nginx.exe"))) { return $env:NGINX_HOME }
    $repoNginx = Join-Path $Proj "frontend\nginx-1.18.0"
    if (Test-Path (Join-Path $repoNginx "nginx.exe")) { return $repoNginx }
    return "D:\BaiduNetdiskDownload\nginx-1.18.0"
}

function Resolve-JdkHome {
    if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME "bin\javac.exe"))) {
        return $env:JAVA_HOME
    }
    $javacCmd = Get-Command javac -ErrorAction SilentlyContinue
    if ($javacCmd) {
        $binDir = Split-Path -Parent $javacCmd.Source
        $candidate = Split-Path -Parent $binDir
        if (Test-Path (Join-Path $candidate "bin\java.exe")) { return $candidate }
    }
    foreach ($root in @("C:\Program Files\Eclipse Adoptium", "C:\Program Files\Java")) {
        if (Test-Path $root) {
            $found = Get-ChildItem -Path $root -Directory -Filter "jdk*" -ErrorAction SilentlyContinue |
                Sort-Object Name -Descending |
                Where-Object { Test-Path (Join-Path $_.FullName "bin\javac.exe") } |
                Select-Object -First 1
            if ($found) { return $found.FullName }
        }
    }
    throw "未找到 JDK（需包含 javac 与 java），请设置 JAVA_HOME 或将 JDK bin 加入 PATH"
}

function Get-JavaMajorVersion([string]$JavacExe) {
    $old = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        $verText = (& $JavacExe -version 2>&1 | Out-String).Trim()
        if ($verText -match 'javac\s+1\.(\d+)') { return [int]$matches[1] }
        if ($verText -match 'javac\s+(\d+)') { return [int]$matches[1] }
        return 8
    } finally {
        $ErrorActionPreference = $old
    }
}

$Nginx   = Resolve-NginxHome
$JdkHome = Resolve-JdkHome
$Javac   = Join-Path $JdkHome "bin\javac.exe"
$Java    = Join-Path $JdkHome "bin\java.exe"
$JavaMajor = Get-JavaMajorVersion $Javac
$Lombok  = Join-Path $env:USERPROFILE ".m2\repository\org\projectlombok\lombok\1.18.46\lombok-1.18.46.jar"
$CpFile  = Join-Path $Proj "target\run-classpath.txt"
$LogDir  = Join-Path $Proj "target\logs"
$JavaLog = Join-Path $LogDir "hmdp-stdout.log"
$JavaErr = Join-Path $LogDir "hmdp-stderr.log"
$AgentLog = Join-Path $LogDir "agent.log"
$AgentErr = Join-Path $LogDir "agent-err.log"

New-Item -ItemType Directory -Force -Path $LogDir | Out-Null

function Get-ListenerPid([int]$Port) {
    $row = netstat -ano | Select-String ":$Port\s" | Select-String "LISTENING" | Select-Object -First 1
    if (-not $row) { return 0 }
    $parts = ($row.Line.Trim() -split '\s+')
    return [int]$parts[$parts.Count - 1]
}
function Test-Listening([int]$Port) { return (Get-ListenerPid $Port) -gt 0 }

function Test-PortExcludedByWinNat([int]$Port) {
    $old = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        $lines = netsh interface ipv4 show excludedportrange protocol=tcp 2>$null
        foreach ($line in $lines) {
            if ($line -match '^\s*(\d+)\s+(\d+)') {
                $start = [int]$matches[1]
                $end = [int]$matches[2]
                if ($Port -ge $start -and $Port -le $end) { return "$start-$end" }
            }
        }
        return $null
    } finally {
        $ErrorActionPreference = $old
    }
}

function Import-DotEnv([string]$Path) {
    if (-not (Test-Path $Path)) { return }
    Get-Content $Path | ForEach-Object {
        $line = $_.Trim().TrimStart([char]0xFEFF)
        if (-not $line -or $line.StartsWith("#")) { return }
        $idx = $line.IndexOf("=")
        if ($idx -lt 1) { return }
        $key = $line.Substring(0, $idx).Trim()
        $value = $line.Substring($idx + 1).Trim()
        $value = $value.Replace("%USERPROFILE%", $env:USERPROFILE)
        if (-not [Environment]::GetEnvironmentVariable($key, "Process")) {
            [Environment]::SetEnvironmentVariable($key, $value, "Process")
        }
    }
}

function Test-DockerRunning {
    $old = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        docker info 2>&1 | Out-Null
        return ($LASTEXITCODE -eq 0)
    }
    finally {
        $ErrorActionPreference = $old
    }
}

function Invoke-NativeCommand([string]$FilePath, [string[]]$Arguments, [string[]]$SkipPatterns) {
    # PowerShell 5.1 在 ErrorActionPreference=Stop 时会把原生程序写到 stderr 的内容当异常，
    # 这里临时放宽并显式检查退出码；JDK 的 Unsafe 警告不会再中断编译。
    $old = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        & $FilePath @Arguments 2>&1 | ForEach-Object {
            $text = [string]$_
            $skip = $false
            if ($SkipPatterns) {
                foreach ($p in $SkipPatterns) {
                    if ($text -match $p) { $skip = $true; break }
                }
            }
            if (-not $skip) { Write-Host "   $text" }
        }
        return $LASTEXITCODE
    }
    finally {
        $ErrorActionPreference = $old
    }
}

function Test-MavenExecutable([string]$Candidate) {
    if (-not $Candidate -or -not (Test-Path $Candidate)) { return $false }
    $old = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        & $Candidate -v 2>&1 | Out-Null
        return ($LASTEXITCODE -eq 0)
    } catch {
        return $false
    } finally {
        $ErrorActionPreference = $old
    }
}

function Resolve-Maven {
    $cmd = Get-Command mvn -ErrorAction SilentlyContinue
    if ($cmd -and (Test-MavenExecutable $cmd.Source)) { return $cmd.Source }

    # IDEA 自带 Maven
    $ideaRoot = "C:\Program Files\JetBrains"
    if (Test-Path $ideaRoot) {
        $ideaMvn = Get-ChildItem -Path $ideaRoot -Directory -ErrorAction SilentlyContinue |
            ForEach-Object { Join-Path $_.FullName "plugins\maven\lib\maven3\bin\mvn.cmd" } |
            Where-Object { Test-MavenExecutable $_ } |
            Select-Object -First 1
        if ($ideaMvn) { return $ideaMvn }
    }

    $toolsDir = Join-Path $env:USERPROFILE ".hmdp\tools"
    $mavenHome = Join-Path $toolsDir "apache-maven-3.9.9"
    $mvnCmd = Join-Path $mavenHome "bin\mvn.cmd"
    if (Test-MavenExecutable $mvnCmd) { return $mvnCmd }

    if (-not (Test-Path $toolsDir)) {
        New-Item -ItemType Directory -Path $toolsDir | Out-Null
    }
    $zip = Join-Path $toolsDir "apache-maven-3.9.9-bin.zip"
    Write-Host "   未找到 Maven，自动下载 3.9.9（约 9MB）..." -ForegroundColor Yellow
    try {
        Invoke-WebRequest -Uri "https://mirrors.aliyun.com/apache/maven/maven-3/3.9.9/binaries/apache-maven-3.9.9-bin.zip" -OutFile $zip -UseBasicParsing -TimeoutSec 120
        Expand-Archive -Path $zip -DestinationPath $toolsDir -Force
        Remove-Item -Path $zip -Force -ErrorAction SilentlyContinue
    }
    catch {
        Write-Warning "Maven 下载失败：$($_.Exception.Message)"
        return $null
    }
    if (Test-Path $mvnCmd) { return $mvnCmd }
    return $null
}

# ---------- 0/8 本地配置 ----------
Write-Host "== 0/8 加载本地环境变量 ==" -ForegroundColor Cyan
if (-not (Test-Path $EnvFile)) {
    $HomeOnly = Split-Path -Parent $EnvFile
    if (-not (Test-Path $HomeOnly)) {
        New-Item -ItemType Directory -Path $HomeOnly | Out-Null
    }
    if (-not (Test-Path $KeyDir)) {
        New-Item -ItemType Directory -Path $KeyDir | Out-Null
    }
    $template = Join-Path $Proj "config\hmdp.env.example"
    if (-not (Test-Path $template)) {
        throw "缺少配置模板：$template"
    }
    $text = [System.IO.File]::ReadAllText($template)
    $text = $text.Replace("%USERPROFILE%", $env:USERPROFILE)
    $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
    [System.IO.File]::WriteAllText($EnvFile, $text, $utf8NoBom)
    Write-Host "   已生成 $EnvFile" -ForegroundColor Green
}
Import-DotEnv $EnvFile

function Save-DbPassword([string]$plain) {
    $lines = @(Get-Content -Path $EnvFile)
    $output = @()
    $found = $false
    foreach ($line in $lines) {
        if ($line.StartsWith("DB_PASSWORD=")) {
            $output += ("DB_PASSWORD=" + $plain)
            $found = $true
        }
        else {
            $output += $line
        }
    }
    if (-not $found) {
        $output += ("DB_PASSWORD=" + $plain)
    }
    $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
    [System.IO.File]::WriteAllLines($EnvFile, $output, $utf8NoBom)
    $env:DB_PASSWORD = $plain
}

function Save-EnvValue([string]$Key, [string]$Value) {
    $lines = @(Get-Content -Path $EnvFile)
    $output = @()
    $found = $false
    foreach ($line in $lines) {
        if ($line.StartsWith("$Key=")) {
            $output += ("$Key=" + $Value)
            $found = $true
        }
        else {
            $output += $line
        }
    }
    if (-not $found) {
        $output += ("$Key=" + $Value)
    }
    $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
    [System.IO.File]::WriteAllLines($EnvFile, $output, $utf8NoBom)
    [Environment]::SetEnvironmentVariable($Key, $Value, "Process")
}

# M4：Java BFF 与 Python 共用的内网 HMAC 密钥；缺失时自动生成并写入本地 env（不入库）
if (-not $env:AGENT_INTERNAL_TOKEN) {
    $newToken = ([guid]::NewGuid().ToString("N") + [guid]::NewGuid().ToString("N"))
    Save-EnvValue "AGENT_INTERNAL_TOKEN" $newToken
    Write-Host "   已生成 AGENT_INTERNAL_TOKEN 并写入 $EnvFile" -ForegroundColor Green
}

if ($DbPassword) {
    Save-DbPassword $DbPassword
}
elseif (-not $env:DB_PASSWORD) {
    try {
        $secure = Read-Host "请输入本机 MySQL 的 DB_PASSWORD（写入本地 env 文件，不入库）" -AsSecureString
        $bstr = [System.Runtime.InteropServices.Marshal]::SecureStringToBSTR($secure)
        try {
            $plain = [System.Runtime.InteropServices.Marshal]::PtrToStringBSTR($bstr)
        }
        finally {
            [System.Runtime.InteropServices.Marshal]::ZeroFreeBSTR($bstr)
        }
        if ($plain) {
            Save-DbPassword $plain
        }
    }
    catch {
        Write-Warning "当前会话无法交互输入密码"
    }
}

if (-not $env:DB_PASSWORD) {
    throw "DB_PASSWORD 未设置：请编辑 $EnvFile，或使用 scripts\init-env.ps1 -DbPassword ***"
}
if (-not $env:IMAGE_UPLOAD_DIR -or -not (Test-Path (Split-Path -Parent $env:IMAGE_UPLOAD_DIR))) {
    $nginxImgs = Join-Path $Nginx "html\hmdp\imgs"
    if (Test-Path $nginxImgs) {
        $env:IMAGE_UPLOAD_DIR = $nginxImgs.Replace("\", "/")
    } else {
        $fallbackUploads = Join-Path $HomeDir "uploads"
        New-Item -ItemType Directory -Force -Path $fallbackUploads | Out-Null
        $env:IMAGE_UPLOAD_DIR = $fallbackUploads.Replace("\", "/")
    }
}
Write-Host "   配置来源：$EnvFile" -ForegroundColor Green

foreach ($p in @(8090, 9876, 10911, 6333)) {
    if (Test-Listening $p) { Write-Host "   提示：端口 $p 已有监听（可能是上次启动的进程）" -ForegroundColor Yellow }
}

# ---------- 1/8 基础设施 ----------
Write-Host "== 1/8 基础设施（RocketMQ / Qdrant）==" -ForegroundColor Cyan
if ($SkipInfra) {
    Write-Host "   已跳过（-SkipInfra）"
} else {
    if (-not (Get-Command docker -ErrorAction SilentlyContinue)) {
        throw "未找到 docker：请安装并启动 Docker Desktop（或使用 -SkipInfra 临时跳过）"
    }
    if (-not (Test-DockerRunning)) { throw "Docker Desktop 未启动，请先启动后重试" }
    # 每次都执行一次 up -d：幂等，同时确保 compose 配置变更被应用、broker 不是重启状态
    & (Join-Path $Proj "scripts\start-infra.ps1")
}

# ---------- 2/8 MySQL / Redis ----------
Write-Host "== 2/8 检查 MySQL / Redis 服务 ==" -ForegroundColor Cyan
foreach ($svc in @("MySQL80", "Redis")) {
    $s = Get-Service $svc -ErrorAction SilentlyContinue
    if (-not $s) { Write-Warning "未找到服务 $svc"; continue }
    if ($s.Status -ne "Running") {
        Write-Host "   启动服务 $svc ..."
        Start-Service $svc
    }
    Write-Host "   $svc = $((Get-Service $svc).Status)"
}

# ---------- 3/8 编译 ----------
Write-Host "== 3/8 编译后端 ==" -ForegroundColor Cyan
$MainClass = Join-Path $Proj "target\classes\com\hmdp\HmDianPingApplication.class"
if ($Rebuild -or -not (Test-Path $MainClass)) {
    if ($Rebuild) {
        $mvnCmd = Resolve-Maven
        if ($mvnCmd) {
            Write-Host "   重新生成 classpath 清单 ..."
            $mvnArgs = @("-q", "-f", (Join-Path $Proj "pom.xml"), "dependency:build-classpath", "-Dmdep.outputFile=$CpFile")
            $mvnExit = Invoke-NativeCommand $mvnCmd $mvnArgs @("Unsafe")
            if ($mvnExit -ne 0) { throw "mvn dependency:build-classpath 失败（exit=$mvnExit）" }
        } else {
            Write-Warning "未找到 Maven 且自动下载失败，跳过 classpath 重生成；新增依赖可能不在 classpath 中"
        }
    }
    if (-not (Test-Path $CpFile)) { throw "缺少依赖清单 $CpFile，请安装 Maven 后执行 mvn dependency:build-classpath -Dmdep.outputFile=target/run-classpath.txt" }
    if (-not (Test-Path $Lombok)) { throw "缺少 Lombok jar：$Lombok" }
    $deps = (Get-Content $CpFile -Raw).Trim()
    $srcList = Join-Path $Proj "target\sources.txt"
    # javac 的 @argfile 会把反斜杠当转义符，且必须用 UTF-8 才能保留中文路径
    $srcFiles = Get-ChildItem (Join-Path $Proj "src\main\java") -Recurse -Filter *.java |
        ForEach-Object { '"' + $_.FullName.Replace("\", "/") + '"' }
    [System.IO.File]::WriteAllLines($srcList, $srcFiles, (New-Object System.Text.UTF8Encoding($false)))
    Write-Host "   编译源码中 (JDK ${JavaMajor}: $JdkHome) ..."
    $javacArgs = @()
    if ($JavaMajor -ge 23) {
        $javacArgs += "-proc:full"
    }
    $javacArgs += @(
        "-processorpath", "$Lombok",
        "-cp", "$deps",
        "-source", "1.8",
        "-target", "1.8",
        "-encoding", "UTF-8",
        # 保留方法参数名，Spring MVC 的 @RequestParam 未显式写 name 时才能正确绑定
        "-parameters",
        "-nowarn",
        "-d", (Join-Path $Proj "target\classes"),
        "@$srcList"
    )
    $javacExit = Invoke-NativeCommand $Javac $javacArgs @(
        "Unsafe", "bootstrap class path", "source value 1.8", "target value 1.8", "deprecat"
    )
    if ($javacExit -ne 0) { throw "编译失败（exit=$javacExit）" }
    Write-Host "   编译完成"
} else {
    Write-Host "   已有编译产物，跳过（需要重编请加 -Rebuild）"
}

# ---------- 4/8 JWT / 委托令牌密钥 ----------
Write-Host "== 4/8 检查 JWT 与委托令牌密钥 ==" -ForegroundColor Cyan
New-Item -ItemType Directory -Force -Path $KeyDir | Out-Null
$jwtPrivate = Join-Path $KeyDir "jwt_private.pem"
$agentPrivate = Join-Path $KeyDir "agent_delegation_private.pem"
if ((-not (Test-Path $jwtPrivate)) -or (-not (Test-Path $agentPrivate))) {
    # KeyGen 默认生成两套密钥；已存在的那套会自动跳过
    $keyExit = Invoke-NativeCommand $Java @("-cp", (Join-Path $Proj "target\classes"), "com.hmdp.tools.KeyGen", $KeyDir, "all") @()
    if ($keyExit -ne 0) { throw "JWT/委托令牌密钥生成失败（exit=$keyExit）" }
} else {
    Write-Host "   密钥已存在：$KeyDir"
}

# ---------- 5/8 启动 Java ----------
Write-Host "== 5/8 启动后端(:$JavaPort) ==" -ForegroundColor Cyan
$excludedJava = Test-PortExcludedByWinNat $JavaPort
if ($excludedJava) {
    throw "端口 $JavaPort 被 Windows Hyper-V/WinNAT 动态保留区间（$excludedJava）占用！临时解决：加参数 -JavaPort 18081 -AgentPort 18090 -SkipNginx；永久解决（管理员 PowerShell）：net stop winnat ; net start winnat"
}
$env:SERVER_PORT = "$JavaPort"
$env:AGENT_BASE_URL = "http://127.0.0.1:$AgentPort"
$env:JAVA_BASE_URL = "http://127.0.0.1:$JavaPort"

$oldPid = Get-ListenerPid $JavaPort
if ($oldPid -gt 0) {
    $p = Get-Process -Id $oldPid -ErrorAction SilentlyContinue
    if ($p -and $p.ProcessName -eq "java") {
        Write-Host "   结束旧后端进程 PID=$oldPid"
        Stop-Process -Id $oldPid -Force
        Start-Sleep -Seconds 2
    } else {
        Write-Warning "$JavaPort 被非 java 进程占用（PID=$oldPid），请自行确认"
    }
}

$deps = (Get-Content $CpFile -Raw).Trim()
# 资源目录放在 classes 前面：Lua / yaml 改动后无需依赖 Maven 重新 copy-resources
$runCp = "$(Join-Path $Proj 'src\main\resources');$(Join-Path $Proj 'target\classes');$deps"

# 数据库预检：密码错误时立即失败，而不是等 Hikari 重试 90 秒
$dbPingClass = Join-Path $Proj "target\classes\com\hmdp\tools\DbPing.class"
if (Test-Path $dbPingClass) {
    Write-Host "   检查数据库连接 ..."
    $dbExit = Invoke-NativeCommand $Java @("-cp", $runCp, "com.hmdp.tools.DbPing") @()
    if ($dbExit -ne 0) {
        throw "数据库连接失败：请确认 DB_PASSWORD 与 MySQL 实际密码一致。配置在 $EnvFile，可执行 start-hmdp.ps1 -DbPassword ""正确密码"" 覆盖后重试"
    }
}

$javaArgs = @()
if ($JavaMajor -ge 9) {
    $javaArgs += @(
        "--add-opens", "java.base/java.lang=ALL-UNNAMED",
        "--add-opens", "java.base/java.util=ALL-UNNAMED",
        "--add-opens", "java.base/java.lang.reflect=ALL-UNNAMED",
        "--add-opens", "java.base/java.io=ALL-UNNAMED"
    )
}
$javaArgs += @(
    "-Dfile.encoding=UTF-8",
    "-cp", $runCp,
    "com.hmdp.HmDianPingApplication"
)
Start-Process -FilePath $Java -ArgumentList $javaArgs -WorkingDirectory $Proj -WindowStyle Hidden `
    -RedirectStandardOutput $JavaLog -RedirectStandardError $JavaErr

$ok = $false
for ($i = 0; $i -lt 90; $i++) {
    Start-Sleep -Seconds 1
    try {
        $r = Invoke-WebRequest -Uri "http://127.0.0.1:$JavaPort/actuator/health" -UseBasicParsing -TimeoutSec 2
        if ($r.StatusCode -eq 200) { $ok = $true; break }
    } catch { }
}
if (-not $ok) {
    Write-Host "后端未能在 90 秒内通过健康检查，日志尾部：" -ForegroundColor Red
    Get-Content $JavaLog -Tail 30 -ErrorAction SilentlyContinue
    Get-Content $JavaErr -Tail 30 -ErrorAction SilentlyContinue
    exit 1
}
Write-Host "   后端已启动 (http://127.0.0.1:$JavaPort/actuator/health)" -ForegroundColor Green

# ---------- 6/8 Python Agent ----------
Write-Host "== 6/8 启动 Python Agent ==" -ForegroundColor Cyan
if ($SkipPython) {
    Write-Host "   已跳过（-SkipPython）"
} else {
    $AgentDir = Join-Path $Proj "agent"
    $Venv = Join-Path $AgentDir ".venv"
    $Py = Join-Path $Venv "Scripts\python.exe"

    if (-not (Test-Path $Py)) {
        Write-Host "   创建虚拟环境 ..."
        $pyLauncher = Get-Command py -ErrorAction SilentlyContinue
        $created = $false

        if ($pyLauncher) {
            foreach ($tag in @("-3.13", "-3.12", "-3.11", "-3")) {
                $checkArgs = @($tag, "-c", "import sys;sys.exit(0 if sys.version_info>=(3,11) else 2)")
                $checkCode = Invoke-NativeCommand $pyLauncher.Source $checkArgs @()
                if ($checkCode -eq 0) {
                    Write-Host "   使用 py $tag"
                    $venvCode = Invoke-NativeCommand $pyLauncher.Source @($tag, "-m", "venv", $Venv) @()
                    if ($venvCode -eq 0 -and (Test-Path $Py)) {
                        $created = $true
                        break
                    }
                }
            }
        }

        if (-not $created) {
            $pythonCmd = Get-Command python -ErrorAction SilentlyContinue
            if ($pythonCmd) {
                $checkArgs = @("-c", "import sys;sys.exit(0 if sys.version_info>=(3,11) else 2)")
                $checkCode = Invoke-NativeCommand $pythonCmd.Source $checkArgs @()
                if ($checkCode -eq 0) {
                    $venvCode = Invoke-NativeCommand $pythonCmd.Source @("-m", "venv", $Venv) @()
                    if ($venvCode -eq 0 -and (Test-Path $Py)) { $created = $true }
                }
            }
        }

        if (-not $created) {
            throw "未找到 Python 3.11+。请安装 Python 3.11/3.12/3.13（https://www.python.org/downloads/），安装时勾选 Add python.exe to PATH，然后重跑本脚本"
        }
    }

    $stamp = Join-Path $Venv ".deps-installed"
    if (-not (Test-Path $stamp)) {
        Write-Host "   安装依赖（首次较慢，几分钟）..."
        $pipCode = Invoke-NativeCommand $Py @("-m", "pip", "install", "--upgrade", "pip") @()
        if ($pipCode -ne 0) { throw "pip 升级失败（exit=$pipCode）" }
        $installCode = Invoke-NativeCommand $Py @("-m", "pip", "install", "-e", $AgentDir) @()
        if ($installCode -ne 0) { throw "Python 依赖安装失败（exit=$installCode），请查看上面的 pip 输出" }
        New-Item -ItemType File -Path $stamp -Force | Out-Null
    }

    $excludedAgent = Test-PortExcludedByWinNat $AgentPort
    if ($excludedAgent) {
        throw "端口 $AgentPort 被 Windows Hyper-V/WinNAT 动态保留区间（$excludedAgent）占用！请加参数 -AgentPort 18090 或以管理员运行 net stop winnat ; net start winnat"
    }
    $oldAgent = Get-ListenerPid $AgentPort
    if ($oldAgent -gt 0) {
        $ap = Get-Process -Id $oldAgent -ErrorAction SilentlyContinue
        if ($ap -and $ap.ProcessName -match "python") {
            Write-Host "   结束旧 Agent 进程 PID=$oldAgent"
            Stop-Process -Id $oldAgent -Force
            Start-Sleep -Seconds 1
        }
    }

    if (-not $env:DEEPSEEK_API_KEY -and $env:LLM_MODE -ne "mock") {
        Write-Host "   未配置 DEEPSEEK_API_KEY：本次以 LLM_MODE=mock 启动；填 Key 后重启即可用真实模型" -ForegroundColor Yellow
        $env:LLM_MODE = "mock"
    }

    Start-Process -FilePath $Py -ArgumentList @(
        "-m", "uvicorn", "app.main:app", "--host", "127.0.0.1", "--port", "$AgentPort",
        "--log-level", "info", "--backlog", "2048", "--limit-concurrency", "256"
    ) -WorkingDirectory $AgentDir -WindowStyle Hidden -RedirectStandardOutput $AgentLog -RedirectStandardError $AgentErr

    $agentOk = $false
    for ($i = 0; $i -lt 45; $i++) {
        Start-Sleep -Seconds 1
        try {
            $ar = Invoke-WebRequest -Uri "http://127.0.0.1:$AgentPort/health" -UseBasicParsing -TimeoutSec 2
            if ($ar.StatusCode -eq 200) { $agentOk = $true; break }
        } catch { }
    }
    if (-not $agentOk) {
        Write-Host "Agent 未能在 45 秒内启动，日志尾部：" -ForegroundColor Red
        Get-Content $AgentErr -Tail 30 -ErrorAction SilentlyContinue
        exit 1
    }
    Write-Host "   Agent 已启动 (http://127.0.0.1:$AgentPort/health)" -ForegroundColor Green
}

# ---------- 7/8 Nginx ----------
Write-Host "== 7/8 检查 Nginx(8080) ==" -ForegroundColor Cyan
if ($SkipNginx) {
    Write-Host "   已跳过（-SkipNginx）"
} elseif (-not (Test-Path (Join-Path $Nginx "nginx.exe"))) {
    Write-Warning "未找到 Nginx：$Nginx（可用 NGINX_HOME 指定）"
} else {
    if (Test-Listening 8080) {
        & (Join-Path $Nginx "nginx.exe") -p "$Nginx\" -c "conf\nginx.conf" -s reload 2>&1 | Out-Null
        Write-Host "   Nginx 已在运行，已重载配置"
    } else {
        Start-Process -FilePath (Join-Path $Nginx "nginx.exe") -WorkingDirectory $Nginx -WindowStyle Hidden
        Start-Sleep -Seconds 2
        Write-Host "   Nginx 已启动 (http://localhost:8080)"
    }
    $nginxConf = Join-Path $Nginx "conf\nginx.conf"
    if ((Test-Path $nginxConf) -and -not (Select-String -Path $nginxConf -Pattern "X-Trace-Id" -Quiet)) {
        Write-Warning "nginx.conf 尚未配置 X-Trace-Id，参见 infra\nginx\hmdp-trace.conf"
    }
}

# ---------- 8/8 汇总 ----------
Write-Host ""
Write-Host "===== 环境就绪 =====" -ForegroundColor Green
Write-Host "  前端页面： http://localhost:8080/login.html"
Write-Host "  Java    ： http://127.0.0.1:$JavaPort/actuator/health"
if (-not $SkipPython) { Write-Host "  Agent   ： http://127.0.0.1:$AgentPort/health" }
Write-Host ""
Write-Host "  日志："
Write-Host "    Java 应用  : $LogDir\hmdp.log"
Write-Host "    Java stdout: $JavaLog"
if (-not $SkipPython) { Write-Host "    Agent      : $AgentLog / $AgentErr" }
Write-Host "    基础设施   : docker compose -f docker-compose.infra.yml logs -f"
Write-Host ""
Write-Host "  验收：powershell -ExecutionPolicy Bypass -File .\scripts\verify-m0.ps1"
Write-Host "  MQ 指标：powershell -ExecutionPolicy Bypass -File .\scripts\check-mq-health.ps1"
if (-not $env:ADMIN_TOKEN) {
    Write-Host "  提示：未配置 ADMIN_TOKEN，/admin/** 管理接口保持关闭（fail-closed）" -ForegroundColor Yellow
}
Write-Host "  提示：若页面样式/脚本异常，浏览器按 Ctrl+F5 强制刷新一次"
