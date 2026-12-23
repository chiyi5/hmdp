<#
  M5-12 RAG 全量重建（真机）

  Java 管理接口创建服务令牌，调用 Python /internal/rag/rebuild：
  新建 <base>_next → 分页拉取 → 切分/embedding → 写入 → 校验数量 → 别名原子切换。
  旧集合保留，可执行 scripts/rollback-rag.ps1 回滚。

  用法：
    powershell -ExecutionPolicy Bypass -File .\scripts\rebuild-rag.ps1
    powershell -ExecutionPolicy Bypass -File .\scripts\rebuild-rag.ps1 -SkipEval
#>
param(
    [string]$JavaBaseUrl = "http://127.0.0.1:8081",
    [string]$AdminToken = $env:ADMIN_TOKEN,
    [string]$OutputDir = "docs\evidence",
    [switch]$SkipEval
)

$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $PSScriptRoot
Set-Location $Root

if (-not $AdminToken) {
    $envFile = Join-Path $env:USERPROFILE ".hmdp\hmdp.env"
    if (Test-Path $envFile) {
        foreach ($line in Get-Content $envFile) {
            if ($line -match '^\s*ADMIN_TOKEN\s*=\s*(.+)$') {
                $AdminToken = $matches[1].Trim().Trim('"').Trim("'")
                break
            }
        }
    }
}
if (-not $AdminToken) { throw "缺少 ADMIN_TOKEN（参数或 %USERPROFILE%\.hmdp\hmdp.env）" }

New-Item -ItemType Directory -Force -Path $OutputDir | Out-Null
$stamp = Get-Date -Format "yyyyMMdd-HHmmss"
$logPath = Join-Path $OutputDir "m5-rebuild-$stamp.json"

Write-Host "[INFO] 调用 Java 管理接口触发重建（可能需要 1-2 分钟）..." -ForegroundColor Cyan
$headers = @{ "X-Admin-Token" = $AdminToken }
$response = Invoke-RestMethod -Method Post -Uri "$JavaBaseUrl/admin/agent/rag/rebuild" `
    -Headers $headers -TimeoutSec 180
$response | ConvertTo-Json -Depth 8 | Tee-Object -FilePath $logPath | Write-Host

if (-not $response.success) { throw "重建失败：$($response.errorMsg)" }
$data = $response.data
Write-Host "[PASS] 重建完成 collection=$($data.collection) points=$($data.points) documents=$($data.documents) chunks=$($data.chunks)" -ForegroundColor Green
Write-Host "[INFO] 回滚命令：powershell -File .\scripts\rollback-rag.ps1 -Collection $($data.previousCollection)"

if (-not $SkipEval) {
    $python = Join-Path $Root "agent\.venv\Scripts\python.exe"
    if (-not (Test-Path $python)) { $python = "python" }
    $evalOut = Join-Path $OutputDir "m5-eval-$stamp.json"
    Push-Location (Join-Path $Root "agent")
    try {
        & $python "scripts\eval_rag.py" --qdrant-mode remote --output (Join-Path $Root $evalOut)
        if ($LASTEXITCODE -ne 0) { Write-Host "[WARN] 评测未达标，见 $evalOut" -ForegroundColor Yellow }
        else { Write-Host "[PASS] 评测达标，见 $evalOut" -ForegroundColor Green }
    } finally { Pop-Location }
}
