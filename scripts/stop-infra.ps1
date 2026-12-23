<#
  停止本地基础设施
  用法：
    powershell -ExecutionPolicy Bypass -File .\scripts\stop-infra.ps1
    powershell -ExecutionPolicy Bypass -File .\scripts\stop-infra.ps1 -RemoveVolumes   # 连数据一起删
#>
param(
    [switch]$RemoveVolumes
)

$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $PSScriptRoot
Set-Location $Root

$dockerArgs = @("compose", "-f", "docker-compose.infra.yml", "down")
if ($RemoveVolumes) { $dockerArgs += "-v" }

docker @dockerArgs
if ($LASTEXITCODE -ne 0) { throw "docker compose down 失败" }
Write-Host "基础设施已停止$(if ($RemoveVolumes) { '，数据卷已删除' } else { '，数据卷保留' })" -ForegroundColor Green
