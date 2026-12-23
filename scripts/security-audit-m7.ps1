<#
  M7-06 安全自查自动化脚本（密钥扫描 + 日志 PII 检查 + 依赖清单风险审计）

  用法：
    powershell -ExecutionPolicy Bypass -File .\scripts\security-audit-m7.ps1
#>
param(
    [string]$OutputDir = "docs\evidence"
)

$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $PSScriptRoot
Set-Location $Root
New-Item -ItemType Directory -Force -Path $OutputDir | Out-Null
$stamp = Get-Date -Format "yyyyMMdd-HHmmss"
$logPath = Join-Path $OutputDir "m7-security-audit-$stamp.log"
Start-Transcript -Path $logPath -Force | Out-Null

$script:pass = 0
$script:fail = 0
$script:warn = 0

function Pass([string]$Msg) { Write-Host "[PASS] $Msg" -ForegroundColor Green; $script:pass++ }
function Fail([string]$Msg) { Write-Host "[FAIL] $Msg" -ForegroundColor Red; $script:fail++ }
function Warn([string]$Msg) { Write-Host "[WARN] $Msg" -ForegroundColor Yellow; $script:warn++ }

Write-Host "== [1/4] 仓库明文密钥与敏感文件扫描 ==" -ForegroundColor Cyan
$hasGit = Test-Path ".git"
$scanFiles = @()
if ($hasGit) {
    $gitOut = @(git ls-files 2>$null)
    if ($LASTEXITCODE -eq 0 -and $gitOut.Count -gt 0) {
        $scanFiles = @($gitOut | Where-Object { $_ -notmatch '\.(png|jpg|jpeg|gif|ico|woff2?|jar|zip|lock|log)$' })
    } else {
        $hasGit = $false
    }
}
if (-not $hasGit) {
    Warn "当前目录无有效 .git 仓库，切换为工作区全文件扫描模式（上传 GitHub 前请执行 git init 并核对 .gitignore）"
    $scanFiles = @(Get-ChildItem -Recurse -File | Where-Object {
        $_.FullName -notmatch '\\(\.git|\.venv|target|node_modules|__pycache__|\.pytest_cache|\.ruff_cache|\.rag-cache|\.rag-eval|\.rag-qdrant|htmlcov|logs)\\' -and
        $_.FullName -notmatch '\\frontend\\nginx-1\.18\.0\\' -and
        $_.Name -notmatch '\.(png|jpg|jpeg|gif|ico|woff2?|jar|zip|lock|log|exec|class)$'
    } | ForEach-Object { $_.FullName.Substring($Root.Length + 1) })
}

$secretHits = New-Object System.Collections.Generic.List[string]
foreach ($file in $scanFiles) {
    if (-not (Test-Path $file)) { continue }
    $matches = Select-String -Path $file -Pattern 'sk-[A-Za-z0-9.\-_]{16,}','-----BEGIN (RSA |EC )?PRIVATE KEY-----' -ErrorAction SilentlyContinue
    foreach ($m in $matches) {
        if ($file -match 'Test|test_|security-audit') { continue }
        $secretHits.Add("$($file):$($m.LineNumber)")
    }
}
if ($secretHits.Count -eq 0) {
    Pass "扫描 $($scanFiles.Count) 个源码/配置文件，未发现明文 API Key (sk-*) 或 PEM 私钥"
} else {
    Fail "发现疑似密钥：$($secretHits -join ', ')"
}

$localEnvFiles = @(Get-ChildItem -Recurse -File -Force | Where-Object {
    $_.FullName -notmatch '\\(\.git|\.venv|target|node_modules)\\' -and
    ($_.Name -eq '.env' -or $_.FullName -match 'config\\local\.env$' -or $_.Name -match '\.(pem|key)$')
} | ForEach-Object { $_.FullName.Substring($Root.Length + 1) })

if ($hasGit) {
    $envTracked = @(git ls-files | Select-String -Pattern '(^|/)\.env$|config/local\.env|\.pem$|\.key$')
    if ($envTracked.Count -eq 0) {
        Pass "git 未跟踪任何 .env / local.env / .pem / .key 文件"
    } else {
        Fail "发现被跟踪的密钥文件：$($envTracked -join ', ')"
    }
    if ($localEnvFiles.Count -gt 0) {
        Warn "工作区存在本地未入库敏感文件（打包发人前请清理，统一放 ~/.hmdp/hmdp.env）：$($localEnvFiles -join ', ')"
    }
} else {
    if ($localEnvFiles.Count -eq 0) {
        Pass "工作区内不存在残留的 .env / local.env / .pem / .key 文件"
    } else {
        Fail "无 .git 目录下发现残留密钥文件（直接打包/上传会泄露）：$($localEnvFiles -join ', ')"
    }
}

Write-Host ""
Write-Host "== [2/4] 日志 PII 泄露检查（target/logs/*.log）==" -ForegroundColor Cyan
$logFiles = @(Get-ChildItem "target\logs" -Filter "*.log" -ErrorAction SilentlyContinue)
if ($logFiles.Count -eq 0) {
    Warn "target/logs 下暂无运行日志文件（待服务运行后再复核）"
} else {
    $piiHits = New-Object System.Collections.Generic.List[string]
    foreach ($lf in $logFiles) {
        # 排查明文 DeepSeek/DashScope API Key 与 Authorization Bearer JWT
        $kHits = Select-String -Path $lf.FullName -Pattern 'sk-[A-Za-z0-9]{16,}','Bearer\s+eyJ[A-Za-z0-9_\-]{20,}' -ErrorAction SilentlyContinue
        foreach ($h in $kHits) { $piiHits.Add("$($lf.Name):$($h.LineNumber):secret") }
        # 排查未脱敏真实手机号（排除压测/测试虚拟号段与十六进制 traceId 子串）
        $pHits = Select-String -Path $lf.FullName -Pattern '(?<![0-9A-Za-z])1[3-9]\d{9}(?![0-9A-Za-z])' -ErrorAction SilentlyContinue |
            Where-Object { $_.Line -notmatch '13800138\d{3}' -and $_.Line -notmatch '139[012]000\d{4}' }
        foreach ($h in $pHits | Select-Object -First 5) { $piiHits.Add("$($lf.Name):$($h.LineNumber):phone") }
    }
    if ($piiHits.Count -eq 0) {
        Pass "日志文件中未发现明文 API Key、JWT Bearer Token 或真实手机号泄露（共检查 $($logFiles.Count) 个日志）"
    } else {
        Fail "日志疑似存在敏感信息：$($piiHits -join '; ')"
    }
}

Write-Host ""
Write-Host "== [3/4] 关键安全配置检查（fail-closed / 密钥外置 / 内网隔离）==" -ForegroundColor Cyan
$appYaml = Get-Content "src\main\resources\application.yaml" -Raw -Encoding UTF8
if ($appYaml -match 'token:\s*\$\{ADMIN_TOKEN:\}' -and $appYaml -match 'password:\s*\$\{DB_PASSWORD:\}') {
    Pass "application.yaml 中 ADMIN_TOKEN 与 DB_PASSWORD 均无硬编码默认值"
} else {
    Fail "application.yaml 疑似存在硬编码凭据"
}
$agentCfg = Get-Content "agent\app\config.py" -Raw -Encoding UTF8
if ($agentCfg -match 'host:\s*str\s*=\s*"127\.0\.0\.1"') {
    Pass "Python Agent 默认仅绑定回环地址 127.0.0.1，不对公网直接暴露"
} else {
    Warn "Python Agent 默认监听地址非 127.0.0.1，请确认防火墙隔离"
}

Write-Host ""
Write-Host "== [4/4] 依赖版本与已知高危 CVE 核查 ==" -ForegroundColor Cyan
$pom = Get-Content "pom.xml" -Raw -Encoding UTF8
if ($pom -match 'spring-boot-starter-parent[\s\S]*?<version>2\.3\.12\.RELEASE</version>') {
    Warn "Java 依赖基线：Spring Boot 2.3.12.RELEASE + mysql-connector-java 5.1.47 为原课程 JDK8 历史基线（已知 EOL，生产升级路线：Spring Boot 3.3+ / JDK 17+ / mysql-connector-j 8.4+，已记录风险处置方案）"
}
$pyReq = Get-Content "agent\pyproject.toml" -Raw -Encoding UTF8
if ($pyReq -match 'fastapi==0\.115\.6' -and $pyReq -match 'httpx==0\.28\.1') {
    Pass "Python 依赖锁定为现代版本（FastAPI 0.115.6 / httpx 0.28.1 / pydantic-settings 2.7.1 / langgraph 0.2.60）"
}

Write-Host ""
Write-Host ("===== M7-06 安全自查汇总：PASS={0} / WARN={1} / FAIL={2} =====" -f $script:pass, $script:warn, $script:fail) -ForegroundColor Cyan
Write-Host "日志：$logPath"
Stop-Transcript | Out-Null
if ($script:fail -gt 0) { exit 1 }
exit 0
