<#
  M5-12 RAG 别名回滚（真机）

  把 hmdp_knowledge_current 别名切回旧集合；只改别名，不删数据。
  用法：
    powershell -ExecutionPolicy Bypass -File .\scripts\rollback-rag.ps1 -Collection hmdp_knowledge_v3_1024
#>
param(
    [Parameter(Mandatory = $true)][string]$Collection,
    [string]$Alias = "hmdp_knowledge_current",
    [string]$QdrantUrl = "http://127.0.0.1:6333"
)

$ErrorActionPreference = "Stop"

Write-Host "[INFO] 校验目标集合存在：$Collection" -ForegroundColor Cyan
$collections = Invoke-RestMethod -Method Get -Uri "$QdrantUrl/collections" -TimeoutSec 10
$names = @($collections.result.collections | ForEach-Object { $_.name })
if ($names -notcontains $Collection) { throw "集合不存在：$Collection" }

$body = @{
    actions = @(
        @{ delete_alias = @{ alias_name = $Alias } },
        @{ create_alias = @{ collection_name = $Collection; alias_name = $Alias } }
    )
} | ConvertTo-Json -Depth 6

Invoke-RestMethod -Method Post -Uri "$QdrantUrl/collections/aliases" -ContentType "application/json" `
    -Body $body -TimeoutSec 15 | Out-Null

$aliases = Invoke-RestMethod -Method Get -Uri "$QdrantUrl/aliases" -TimeoutSec 10
$current = @($aliases.result.aliases | Where-Object { $_.alias_name -eq $Alias })[0]
if (-not $current) { throw "回滚后未找到别名 $Alias" }
Write-Host "[PASS] 别名 $Alias -> $($current.collection_name)" -ForegroundColor Green
