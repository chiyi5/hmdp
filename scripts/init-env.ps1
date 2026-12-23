<#
  初始化本地环境（一次性）：
  - 创建 %USERPROFILE%\.hmdp\{keys,logs}
  - 从 config\hmdp.env.example 生成本地 %USERPROFILE%\.hmdp\hmdp.env（不入库）
  - 缺 DB_PASSWORD 时询问一次并写入本地 env 文件

  用法：
    powershell -ExecutionPolicy Bypass -File .\scripts\init-env.ps1
    powershell -ExecutionPolicy Bypass -File .\scripts\init-env.ps1 -DbPassword "***"
    powershell -ExecutionPolicy Bypass -File .\scripts\init-env.ps1 -Force
#>
param(
    [string]$DbPassword,
    [switch]$Force
)

$ErrorActionPreference = "Stop"

$Root = Split-Path -Parent $PSScriptRoot
$HomeDir = Join-Path $env:USERPROFILE ".hmdp"
$KeysDir = Join-Path $HomeDir "keys"
$LogDir = Join-Path $HomeDir "logs"
$EnvFile = Join-Path $HomeDir "hmdp.env"
$Template = Join-Path $Root "config\hmdp.env.example"

if (-not (Test-Path $HomeDir)) {
    New-Item -ItemType Directory -Path $HomeDir | Out-Null
}
if (-not (Test-Path $KeysDir)) {
    New-Item -ItemType Directory -Path $KeysDir | Out-Null
}
if (-not (Test-Path $LogDir)) {
    New-Item -ItemType Directory -Path $LogDir | Out-Null
}

if (-not (Test-Path $Template)) {
    throw "缺少模板：$Template"
}

if ($Force -or (-not (Test-Path $EnvFile))) {
    $templateText = [System.IO.File]::ReadAllText($Template)
    $templateText = $templateText.Replace("%USERPROFILE%", $env:USERPROFILE)
    $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
    [System.IO.File]::WriteAllText($EnvFile, $templateText, $utf8NoBom)
    Write-Host "   已生成 $EnvFile" -ForegroundColor Green
}
else {
    Write-Host "   已存在 $EnvFile，保留现有配置（-Force 可覆盖）"
}

$lines = @(Get-Content -Path $EnvFile)
$currentPassword = ""
foreach ($line in $lines) {
    if ($line.StartsWith("DB_PASSWORD=")) {
        $currentPassword = $line.Substring(12)
    }
}

$newPassword = $DbPassword
if ((-not $newPassword) -and (-not $currentPassword)) {
    try {
        $secure = Read-Host "请输入本机 MySQL 的 DB_PASSWORD（只写入本地 env 文件，不入库）" -AsSecureString
        $bstr = [System.Runtime.InteropServices.Marshal]::SecureStringToBSTR($secure)
        try {
            $newPassword = [System.Runtime.InteropServices.Marshal]::PtrToStringBSTR($bstr)
        }
        finally {
            [System.Runtime.InteropServices.Marshal]::ZeroFreeBSTR($bstr)
        }
    }
    catch {
        Write-Warning "当前会话无法交互输入，请手动编辑 $EnvFile 填写 DB_PASSWORD"
    }
}

if ($newPassword) {
    $found = $false
    $output = @()
    foreach ($line in $lines) {
        if ($line.StartsWith("DB_PASSWORD=")) {
            $output += ("DB_PASSWORD=" + $newPassword)
            $found = $true
        }
        else {
            $output += $line
        }
    }
    if (-not $found) {
        $output += ("DB_PASSWORD=" + $newPassword)
    }
    $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
    [System.IO.File]::WriteAllLines($EnvFile, $output, $utf8NoBom)
}

Write-Host ""
Write-Host "本地环境目录：$HomeDir" -ForegroundColor Green
Write-Host "  密钥目录：$KeysDir"
Write-Host "  配置文件：$EnvFile"
Write-Host "  日志目录：$LogDir"
