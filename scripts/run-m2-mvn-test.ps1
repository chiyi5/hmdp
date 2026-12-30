<#
  在真机执行 Maven 全量单测并留证（M2 DoD）。
  输出：docs\evidence\m2-mvn-test-<timestamp>.log
  用法：
    powershell -ExecutionPolicy Bypass -File .\scripts\run-m2-mvn-test.ps1
#>
param(
    [string]$EvidenceDir = "docs\evidence"
)

$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $PSScriptRoot
Set-Location $Root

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
    $toolsMvn = Get-ChildItem (Join-Path $env:USERPROFILE ".hmdp\tools") -Recurse -Filter mvn.cmd -ErrorAction SilentlyContinue |
        Where-Object { Test-MavenExecutable $_.FullName } |
        Select-Object -First 1
    if ($toolsMvn) { return $toolsMvn.FullName }
    $idea = Get-ChildItem "C:\Program Files\JetBrains" -Recurse -Filter mvn.cmd -ErrorAction SilentlyContinue |
        Where-Object { Test-MavenExecutable $_.FullName } |
        Select-Object -First 1
    if ($idea) { return $idea.FullName }
    return $null
}

$mvn = Resolve-Maven
if (-not $mvn) { throw "未找到 Maven" }

New-Item -ItemType Directory -Force -Path (Join-Path $Root $EvidenceDir) | Out-Null
$log = Join-Path $Root (Join-Path $EvidenceDir ("m2-mvn-test-" + (Get-Date -Format "yyyyMMdd-HHmmss") + ".log"))

Write-Host "== Maven / Java ==" -ForegroundColor Cyan
& $mvn -v
Write-Host ""
Write-Host "== mvn test（日志：$log）==" -ForegroundColor Cyan

$oldEap = $ErrorActionPreference
$ErrorActionPreference = "Continue"
try {
    $output = & $mvn -B test 2>&1
    $exitCode = $LASTEXITCODE
    $output | Out-File -FilePath $log -Encoding UTF8
    $output | ForEach-Object { Write-Host $_ }
}
finally {
    $ErrorActionPreference = $oldEap
}

$content = Get-Content $log -Raw
$match = [regex]::Matches($content, "Tests run:\s*(\d+),\s*Failures:\s*(\d+),\s*Errors:\s*(\d+),\s*Skipped:\s*(\d+)") |
    Select-Object -Last 1
if (-not $match) {
    throw "未能解析测试结果，退出码=$exitCode，日志：$log"
}
$run = [int]$match.Groups[1].Value
$failures = [int]$match.Groups[2].Value
$errors = [int]$match.Groups[3].Value
$skipped = [int]$match.Groups[4].Value
Write-Host ""
Write-Host ("用例：run={0} failures={1} errors={2} skipped={3}" -f $run, $failures, $errors, $skipped)
if ($exitCode -ne 0 -or $failures -ne 0 -or $errors -ne 0 -or $run -eq 0) {
    throw "Maven 测试未通过（exit=$exitCode），日志：$log"
}
Write-Host "===== 真机单测通过：$run/$run，日志：$log =====" -ForegroundColor Green
