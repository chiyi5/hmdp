<#
  M5 RAG 验证（G5 证据脚本）

  覆盖：
  1. 依赖健康：Java / Python / Qdrant
  2. M5-02 批量取数：四类文档可分页拉取；无令牌 401；scope 不足 403
  3. M5-07 状态回写：rag:sync scope 可写，非法哈希/类型被拒
  4. M5-12 全量重建：新集合 + 别名原子切换 + 旧集合保留
  5. M5-11 内容同步：修改店铺 → 30 秒内 tb_rag_document 更新时间推进；删除后状态置 0，再恢复
  6. M5-13 评测：60 条黄金问题（离线语料，真实 Qdrant；有 Key 时真实 embedding）
  7. Python 单测全量回归

  前置：
  - start-hmdp.ps1 已启动 Java/Python/Qdrant，ADMIN_TOKEN 已配置
  - 已执行 mvn compile（target\classes 与 target\run-classpath.txt 存在）
  - agent\.venv 已安装依赖

  用法：
    powershell -ExecutionPolicy Bypass -File .\scripts\verify-m5.ps1
    powershell -ExecutionPolicy Bypass -File .\scripts\verify-m5.ps1 -SkipMutating -SkipEval
#>
param(
    [string]$ApiBaseUrl = "http://127.0.0.1:8080",
    [string]$InternalBaseUrl = "http://127.0.0.1:8081",
    [string]$AgentBaseUrl = "http://127.0.0.1:8090",
    [string]$QdrantUrl = "http://127.0.0.1:6333",
    [string]$AdminToken = $env:ADMIN_TOKEN,
    [string]$KeyDir = (Join-Path $env:USERPROFILE ".hmdp\keys"),
    [string]$OutputDir = "docs\evidence",
    [switch]$SkipMutating,
    [switch]$SkipEval
)

$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $PSScriptRoot
Set-Location $Root
New-Item -ItemType Directory -Force -Path $OutputDir | Out-Null
$stamp = Get-Date -Format "yyyyMMdd-HHmmss"
$logPath = Join-Path $OutputDir "m5-verify-$stamp.log"
Start-Transcript -Path $logPath -Force | Out-Null

$script:pass = 0
$script:fail = 0
$script:skip = 0
function Pass([string]$Message) { Write-Host "[PASS] $Message" -ForegroundColor Green; $script:pass++ }
function Fail([string]$Message) { Write-Host "[FAIL] $Message" -ForegroundColor Red; $script:fail++ }
function Skip([string]$Message) { Write-Host "[SKIP] $Message" -ForegroundColor Yellow; $script:skip++ }

function Get-AdminHeaders { return @{ "X-Admin-Token" = $AdminToken } }

# ADMIN_TOKEN 从环境或 hmdp.env 读取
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

$ClasspathFile = Join-Path $Root "target\run-classpath.txt"
if (-not (Test-Path $ClasspathFile)) { throw "缺少 $ClasspathFile，请先 mvn dependency:build-classpath 或 start-hmdp.ps1 -Rebuild" }
$Deps = (Get-Content $ClasspathFile -Raw).Trim()
$RunCp = "$(Join-Path $Root 'target\classes');$Deps"
$Java = (Get-Command java -ErrorAction Stop).Source

function New-ServiceToken([string]$Scopes = "tools:read,rag:sync", [long]$UserId = 0) {
    return (& $Java -cp $RunCp com.hmdp.tools.DelegationTokenCli $KeyDir $UserId "rag-verify" $Scopes 600 2>&1).Trim()
}

function Get-Documents([string]$DocType, [int]$Limit = 50) {
    $result = Invoke-RestMethod -Method Get -Headers (Get-AdminHeaders) `
        -Uri "$InternalBaseUrl/admin/agent/rag/documents?docType=$DocType&limit=$Limit" -TimeoutSec 15
    if (-not $result.success) { throw "documents 接口失败：$($result.errorMsg)" }
    return $result
}

function Invoke-AdminSync([string]$DocType, [long]$SourceId, [string]$Op) {
    $result = Invoke-RestMethod -Method Post -Headers (Get-AdminHeaders) -TimeoutSec 20 `
        -Uri "$InternalBaseUrl/admin/agent/rag/sync?docType=$DocType&sourceId=$SourceId&op=$Op"
    if (-not $result.success) { throw "sync 接口失败：$($result.errorMsg)" }
    return $result
}

# ---------- 1. 依赖健康 ----------
try {
    $health = Invoke-RestMethod -Method Get -Uri "$InternalBaseUrl/actuator/health" -TimeoutSec 10
    if ($health.status -eq "UP") { Pass "Java health=UP" } else { Fail "Java health=$($health.status)" }
} catch { Fail "Java health 不可达：$($_.Exception.Message)" }

try {
    $agentHealth = Invoke-RestMethod -Method Get -Uri "$AgentBaseUrl/health" -TimeoutSec 10
    if ($agentHealth.status -in @("ok", "degraded")) { Pass "Python health=$($agentHealth.status) llm=$($agentHealth.llmMode)" }
    else { Fail "Python health 异常" }
} catch { Fail "Python health 不可达：$($_.Exception.Message)" }

try {
    $collections = Invoke-RestMethod -Method Get -Uri "$QdrantUrl/collections" -TimeoutSec 10
    Pass "Qdrant 可访问，集合数=$(@($collections.result.collections).Count)"
} catch { Fail "Qdrant 不可达：$($_.Exception.Message)" }

try {
    $internalHealth = Invoke-RestMethod -Method Get -Uri "$AgentBaseUrl/internal/health" -TimeoutSec 10
    if ($internalHealth.qdrant -eq "up") { Pass "Python→Qdrant 健康检查 up" } else { Fail "Python→Qdrant=$($internalHealth.qdrant)" }
} catch { Fail "Python internal/health 不可达" }

try {
    $stats = Invoke-RestMethod -Method Get -Uri "$AgentBaseUrl/internal/rag/stats" -TimeoutSec 15
    if ([int]$stats.data.points -ge 0) {
        Pass "RAG stats points=$($stats.data.points) embedding=$($stats.data.embedding.mode) rerank=$($stats.data.retrieval.rerank.mode)"
        if ($stats.data.embedding.mode -eq "mock") {
            Write-Host "[WARN] embedding=mock（未配置 DASHSCOPE_API_KEY）：本次只证明链路，不是语义基线" -ForegroundColor Yellow
        }
    } else {
        Fail "Qdrant 客户端不可用（points=-1）：检查 HTTP(S)_PROXY 是否劫持 127.0.0.1"
    }
} catch { Fail "RAG stats 不可达：$($_.Exception.Message)" }

# ---------- 2. 批量取数 + scope ----------
$serviceToken = $null
try {
    $serviceToken = New-ServiceToken "tools:read,rag:sync" 0
    if ($serviceToken.Split('.').Length -eq 3) { Pass "服务委托令牌签发成功" } else { Fail "服务令牌格式异常" }
} catch { Fail "服务令牌签发失败：$($_.Exception.Message)" }

$shopDocs = $null
$verifyCommentId = $null
$commentCount = -1

# 源数据计数：区分“源库本来没数据”和“取数/索引坏了”；评论为空时创建一条验收评论
if ($AdminToken) {
    try {
        $counts = Invoke-RestMethod -Method Get -Headers (Get-AdminHeaders) -TimeoutSec 15 `
            -Uri "$InternalBaseUrl/admin/agent/rag/source-counts"
        if ($counts.success) {
            $commentCount = [long]$counts.data.commentGroups
            Pass "源数据计数 shop=$($counts.data.shop) blog=$($counts.data.blog) commentGroups=$commentCount faq=$($counts.data.faq)"
            if ($commentCount -eq 0 -and -not $SkipMutating) {
                $created = Invoke-RestMethod -Method Post -Headers (Get-AdminHeaders) -TimeoutSec 20 `
                    -Uri "$InternalBaseUrl/admin/agent/rag/verify/comment?marker=M5-verification-comment"
                if (-not $created.success -or -not $created.data.commentId) {
                    Fail "创建验收评论失败：$($created.errorMsg)"
                } else {
                    $verifyCommentId = [long]$created.data.commentId
                    Write-Host "[INFO] 源库无评论，已创建验收评论 id=$verifyCommentId（shopId=$($created.data.shopId)）" -ForegroundColor Yellow
                }
            }
        } else { Fail "源数据计数失败：$($counts.errorMsg)" }
    } catch { Fail "源数据计数接口不可用：$($_.Exception.Message)" }
} else {
    Skip "未配置 ADMIN_TOKEN，跳过源数据计数与评论验收"
}

if ($serviceToken) {
    $headers = @{ Authorization = "Bearer $serviceToken" }
    try {
        $resp = Invoke-RestMethod -Method Get -Headers $headers -TimeoutSec 15 `
            -Uri "$InternalBaseUrl/internal/agent/rag/docs?docType=shop&page=1&size=2"
        if ($resp.code -eq "OK" -and @($resp.data.items).Count -ge 1) {
            Pass "shop 文档分页拉取 items=$(@($resp.data.items).Count) total=$($resp.data.total)"
            $shopDocs = $resp.data
        } else { Fail "shop 文档为空或 code=$($resp.code)" }
    } catch { Fail "shop 文档拉取失败：$($_.Exception.Message)" }

    foreach ($type in @("blog", "faq")) {
        try {
            $resp = Invoke-RestMethod -Method Get -Headers $headers -TimeoutSec 15 `
                -Uri "$InternalBaseUrl/internal/agent/rag/docs?docType=$type&page=1&size=2"
            if ($resp.code -eq "OK" -and @($resp.data.items).Count -ge 1) {
                Pass "$type 文档分页拉取 items=$(@($resp.data.items).Count) total=$($resp.data.total)"
            } else { Fail "$type 文档为空或 code=$($resp.code)" }
        } catch { Fail "$type 文档拉取失败：$($_.Exception.Message)" }
    }

    # comment：源库可能本来没有评论；如有验收评论，最多等 30 秒等 MQ → 索引链路完成
    $commentOk = $false
    $commentTotal = 0
    $resp = $null
    $commentDeadline = (Get-Date).AddSeconds(30)
    do {
        try {
            $resp = Invoke-RestMethod -Method Get -Headers $headers -TimeoutSec 15 `
                -Uri "$InternalBaseUrl/internal/agent/rag/docs?docType=comment&page=1&size=2"
            $commentTotal = [int]$resp.data.total
            if ($resp.code -eq "OK" -and @($resp.data.items).Count -ge 1) { $commentOk = $true; break }
        } catch { }
        Start-Sleep -Seconds 2
    } while ((Get-Date) -lt $commentDeadline)

    if ($commentOk) {
        Pass "comment 文档分页拉取 items=$(@($resp.data.items).Count) total=$commentTotal"
    } elseif ($commentCount -eq 0 -and $SkipMutating) {
        Skip "源库无评论，且本次跳过变更（-SkipMutating）"
    } elseif ($commentCount -eq 0) {
        Fail "源库无评论，且验收评论未在 30 秒内索引（检查 CONTENT_CHANGED → 消费者 → Python）"
    } else {
        Fail "comment 文档为空（源库 commentGroups=$commentCount）"
    }

    # 验收评论保留到脚本结束再清理：让全量重建也覆盖评论文档，证据更完整

    try {
        Invoke-RestMethod -Method Get -TimeoutSec 10 `
            -Uri "$InternalBaseUrl/internal/agent/rag/docs?docType=shop&page=1&size=1" | Out-Null
        Fail "无令牌访问文档接口未被拒绝"
    } catch {
        if ($_.Exception.Response.StatusCode.value__ -eq 401) { Pass "无令牌访问 → 401" }
        else { Fail "无令牌访问返回 $($_.Exception.Response.StatusCode.value__)" }
    }

    try {
        $readOnly = New-ServiceToken "tools:read" 0
        $body = @{ items = @(@{ docType = "shop"; sourceId = 1; contentHash = (("a" * 64) -join ""); version = 1; chunkCount = 1; status = 1 }) } | ConvertTo-Json -Depth 5
        Invoke-RestMethod -Method Post -Headers @{ Authorization = "Bearer $readOnly" } -ContentType "application/json" `
            -Body $body -Uri "$InternalBaseUrl/internal/agent/rag/docs/status" -TimeoutSec 10 | Out-Null
        Fail "只读令牌写状态未被拒绝"
    } catch {
        if ($_.Exception.Response.StatusCode.value__ -eq 403) { Pass "只读令牌写状态 → 403（fail-closed）" }
        else { Fail "只读令牌写状态返回 $($_.Exception.Response.StatusCode.value__)" }
    }

    try {
        # 显式写 JSON：PowerShell 5.1 的 ConvertTo-Json 会把单元素数组折叠成对象
        $badHash = '{"items":[{"docType":"shop","sourceId":1,"contentHash":"short","version":1,"chunkCount":1,"status":1}]}'
        Invoke-RestMethod -Method Post -Headers $headers -ContentType "application/json" -Body $badHash `
            -Uri "$InternalBaseUrl/internal/agent/rag/docs/status" -TimeoutSec 10 | Out-Null
        Fail "非法 contentHash 未被拒绝"
    } catch {
        if ($_.Exception.Response.StatusCode.value__ -eq 400) { Pass "非法 contentHash → 400" }
        else { Fail "非法 contentHash 返回 $($_.Exception.Response.StatusCode.value__)" }
    }
}

# ---------- 3. 全量重建 ----------
if (-not $AdminToken) {
    Skip "未配置 ADMIN_TOKEN，跳过重建/同步/评测"
} else {
    try {
        Write-Host "[INFO] 触发全量重建..." -ForegroundColor Cyan
        $rebuild = Invoke-RestMethod -Method Post -Headers (Get-AdminHeaders) `
            -Uri "$InternalBaseUrl/admin/agent/rag/rebuild" -TimeoutSec 240
        if ($rebuild.success -and $rebuild.data.points -gt 0 -and $rebuild.data.collection -match "_next_") {
            Pass "全量重建完成 collection=$($rebuild.data.collection) points=$($rebuild.data.points) docs=$($rebuild.data.documents)"
            $prev = $rebuild.data.previousCollection
            if ($prev) {
                $aliases = Invoke-RestMethod -Method Get -Uri "$QdrantUrl/aliases" -TimeoutSec 10
                $current = @($aliases.result.aliases | Where-Object { $_.alias_name -eq "hmdp_knowledge_current" })[0]
                if ($current -and $current.collection_name -eq $rebuild.data.collection) {
                    Pass "别名切换成功：hmdp_knowledge_current -> $($current.collection_name)"
                } else { Fail "别名未指向新集合" }
                $freshCollections = Invoke-RestMethod -Method Get -Uri "$QdrantUrl/collections" -TimeoutSec 10
                $names = @($freshCollections.result.collections | ForEach-Object { $_.name })
                if ($names -contains $prev) { Pass "旧集合保留：$prev" } else { Fail "旧集合丢失：$prev" }
            } else { Skip "首次重建，无旧集合可比" }

            $statsAfterRebuild = Invoke-RestMethod -Method Get -Uri "$AgentBaseUrl/internal/rag/stats" -TimeoutSec 15
            if ([int]$statsAfterRebuild.data.points -eq [int]$rebuild.data.points) {
                Pass "别名指向的集合点数与重建结果一致：$($statsAfterRebuild.data.points)"
            } else {
                Fail "stats points=$($statsAfterRebuild.data.points) 与重建 points=$($rebuild.data.points) 不一致"
            }

            $countsAfter = Invoke-RestMethod -Method Get -Headers (Get-AdminHeaders) -TimeoutSec 15 `
                -Uri "$InternalBaseUrl/admin/agent/rag/source-counts"
            $idx = $countsAfter.data.indexed
            $src = $countsAfter.data
            if ([long]$idx.shop -eq [long]$src.shop -and [long]$idx.blog -eq [long]$src.blog `
                -and [long]$idx.comment -eq [long]$src.commentGroups -and [long]$idx.faq -eq [long]$src.faq) {
                Pass "索引数量与源数据一致 shop=$($idx.shop) blog=$($idx.blog) comment=$($idx.comment) faq=$($idx.faq)"
            } else {
                Fail "索引数量与源数据不一致 indexed=$($idx | ConvertTo-Json -Compress) source=$($src | ConvertTo-Json -Compress)"
            }
        } else { Fail "重建返回异常：$($rebuild | ConvertTo-Json -Depth 4)" }
    } catch { Fail "全量重建失败：$($_.Exception.Message)" }

    # ---------- 4. 内容变更同步（真实修改店铺名） ----------
    if ($SkipMutating) {
        Skip "跳过错变同步（-SkipMutating）"
    } elseif ($shopDocs -and @($shopDocs.items).Count -ge 1) {
        $shop = $shopDocs.items[0]
        $shopId = [long]$shop.sourceId
        # 直接走 Java 8081：Nginx 8080 可能没重载最新配置，且这里不需要经过 BFF
        $originalName = $shop.meta.title
        try {
            if (-not $originalName) {
                $detail = Invoke-RestMethod -Method Get -Uri "$InternalBaseUrl/shop/$shopId" -TimeoutSec 10
                $originalName = $detail.data.name
            }
            $marker = "M5验证$(Get-Date -Format 'HHmmss')"
            $started = (Get-Date).ToString("yyyy-MM-ddTHH:mm:ss")
            $updateBody = @{ id = $shopId; name = "$originalName$marker" } | ConvertTo-Json
            $updateBytes = [System.Text.Encoding]::UTF8.GetBytes($updateBody)
            Invoke-RestMethod -Method Put -Uri "$InternalBaseUrl/shop" -ContentType "application/json; charset=utf-8" `
                -Body $updateBytes -TimeoutSec 15 | Out-Null

            $deadline = (Get-Date).AddSeconds(30)
            $synced = $false
            while ((Get-Date) -lt $deadline) {
                $documents = Get-Documents "shop" 100
                $hit = @($documents.data | Where-Object { [long]$_.sourceId -eq $shopId })[0]
                if ($hit -and $hit.updatedAt -gt $started) { $synced = $true; break }
                Start-Sleep -Seconds 2
            }
            if ($synced) { Pass "修改店铺后 30 秒内索引状态更新（sourceId=$shopId）" }
            else { Fail "修改店铺后 30 秒内未看到索引更新" }
        } catch { Fail "店铺变更同步验证失败：$($_.Exception.Message)" }
        finally {
            if ($originalName) {
                $restore = @{ id = $shopId; name = $originalName } | ConvertTo-Json
                $restoreBytes = [System.Text.Encoding]::UTF8.GetBytes($restore)
                try {
                    Invoke-RestMethod -Method Put -Uri "$InternalBaseUrl/shop" -ContentType "application/json; charset=utf-8" `
                        -Body $restoreBytes -TimeoutSec 15 | Out-Null
                } catch { }
            }
        }
    } else { Skip "没有可用 shop 文档，跳过变更同步" }

    # ---------- 5. 删除同步 ----------
    if ($SkipMutating) {
        Skip "跳过删除同步（-SkipMutating）"
    } else {
        try {
            $faqDocs = Invoke-RestMethod -Method Get -Headers @{ Authorization = "Bearer $serviceToken" } -TimeoutSec 15 `
                -Uri "$InternalBaseUrl/internal/agent/rag/docs?docType=faq&page=1&size=1"
            $faqId = [long]$faqDocs.data.items[0].sourceId
            $statsBefore = Invoke-RestMethod -Method Get -Uri "$AgentBaseUrl/internal/rag/stats" -TimeoutSec 15
            Invoke-AdminSync "faq" $faqId "DELETE" | Out-Null

            $deleted = $false
            $deleteDeadline = (Get-Date).AddSeconds(30)
            do {
                $documents = Get-Documents "faq" 100
                $row = @($documents.data | Where-Object { [long]$_.sourceId -eq $faqId })[0]
                if ($row -and [int]$row.status -eq 0) { $deleted = $true; break }
                Start-Sleep -Seconds 2
            } while ((Get-Date) -lt $deleteDeadline)
            if ($deleted) { Pass "删除事件后状态置 0（faq=$faqId）" }
            else { Fail "删除事件后 30 秒内状态未置 0（faq=$faqId）" }

            $statsAfter = Invoke-RestMethod -Method Get -Uri "$AgentBaseUrl/internal/rag/stats" -TimeoutSec 15
            if ([int]$statsAfter.data.points -lt [int]$statsBefore.data.points) {
                Pass "删除后向量点数下降 $($statsBefore.data.points) -> $($statsAfter.data.points)"
            } else {
                Fail "删除后向量点数未下降（$($statsBefore.data.points) -> $($statsAfter.data.points)）"
            }

            Invoke-AdminSync "faq" $faqId "UPSERT" | Out-Null
            $restored = $false
            $restoreDeadline = (Get-Date).AddSeconds(30)
            do {
                $documents = Get-Documents "faq" 100
                $row = @($documents.data | Where-Object { [long]$_.sourceId -eq $faqId })[0]
                if ($row -and [int]$row.status -eq 1) { $restored = $true; break }
                Start-Sleep -Seconds 2
            } while ((Get-Date) -lt $restoreDeadline)
            $statsRestored = Invoke-RestMethod -Method Get -Uri "$AgentBaseUrl/internal/rag/stats" -TimeoutSec 15
            if ($restored -and [int]$statsRestored.data.points -ge [int]$statsBefore.data.points) {
                Pass "删除文档已恢复索引（faq=$faqId，points=$($statsRestored.data.points)）"
            } else {
                Fail "删除文档恢复失败（status=$($row.status) points=$($statsRestored.data.points)）"
            }
        } catch { Fail "删除同步验证失败：$($_.Exception.Message)" }
    }

    # ---------- 6. 评测 ----------
    if ($SkipEval) {
        Skip "跳过评测（-SkipEval）"
    } else {
        $python = Join-Path $Root "agent\.venv\Scripts\python.exe"
        if (-not (Test-Path $python)) { $python = "python" }
        $evalOut = Join-Path $Root (Join-Path $OutputDir "m5-eval-$stamp.json")
        Push-Location (Join-Path $Root "agent")
        try {
            & $python "scripts\eval_rag.py" --qdrant-mode remote --no-gate --output $evalOut
            if (Test-Path $evalOut) {
                $report = Get-Content $evalOut -Raw | ConvertFrom-Json
                if ($report.metrics.recallAt5 -ge 0.80) { Pass "Recall@5=$($report.metrics.recallAt5) ≥ 0.80" } else { Fail "Recall@5=$($report.metrics.recallAt5) < 0.80" }
                if ($report.metrics.citationAccuracy -ge 0.95) { Pass "引用准确率=$($report.metrics.citationAccuracy) ≥ 0.95" } else { Fail "引用准确率=$($report.metrics.citationAccuracy) < 0.95" }
                if ($report.metrics.retrievalP95Ms -lt 300) { Pass "检索 P95=$($report.metrics.retrievalP95Ms)ms < 300ms" } else { Fail "检索 P95=$($report.metrics.retrievalP95Ms)ms ≥ 300ms" }
                Pass "评测报告：$evalOut（embedding=$($report.config.embedding.mode)）"
            } else { Fail "评测报告未生成" }
        } catch { Fail "评测失败：$($_.Exception.Message)" }
        finally { Pop-Location }
    }
}

# ---------- 7. Python 单测 ----------
$python = Join-Path $Root "agent\.venv\Scripts\python.exe"
if (-not (Test-Path $python)) { $python = "python" }
Push-Location (Join-Path $Root "agent")
try {
    $oldPref = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        & $python "-c" "import pytest" 2>&1 | Out-Null
        if ($LASTEXITCODE -ne 0) {
            Write-Host "[INFO] agent venv 缺 pytest，安装 dev 依赖 ..." -ForegroundColor Yellow
            & $python "-m" "pip" "install" "pytest==8.3.4" "pytest-asyncio==0.25.0"
            if ($LASTEXITCODE -ne 0) {
                Fail "安装 pytest 失败（pip exit=$LASTEXITCODE），请手动执行：agent\.venv\Scripts\python.exe -m pip install -e agent[dev]"
                throw "skip-pytest"
            }
        }
        $pytestOut = & $python "-m" "pytest" "-q" "-p" "no:warnings" 2>&1
        $pytestCode = $LASTEXITCODE
        $pytestLines = @($pytestOut)
    } finally {
        $ErrorActionPreference = $oldPref
    }
    if ($pytestCode -eq 0) {
        $summary = ($pytestLines | Where-Object { $_ -match "passed" } | Select-Object -Last 1)
        if (-not $summary) { $summary = "exit=0" }
        Pass "Python 单测通过：$($summary.Trim())"
    } else {
        $tail = ($pytestLines | Select-Object -Last 40) -join "`n"
        Fail "Python 单测失败（exit=$pytestCode）：`n$tail"
    }
} catch {
    if ($_.Exception.Message -ne "skip-pytest") {
        Fail "Python 单测执行失败：$($_.Exception.Message)"
    }
}
finally { Pop-Location }

# 兜底清理：注释验收过程中途失败（例如服务令牌签发失败）时也不留下测试评论
if ($verifyCommentId) {
    try {
        Invoke-RestMethod -Method Delete -Headers (Get-AdminHeaders) -TimeoutSec 20 `
            -Uri "$InternalBaseUrl/admin/agent/rag/verify/comment/$verifyCommentId" | Out-Null
        Write-Host "[INFO] 兜底清理验收评论 id=$verifyCommentId" -ForegroundColor Cyan
    } catch {
        Write-Host "[WARN] 兜底清理验收评论失败 id=$verifyCommentId" -ForegroundColor Yellow
    }
}

Write-Host ""
Write-Host "==== M5 验证结果：PASS=$script:pass FAIL=$script:fail SKIP=$script:skip ====" -ForegroundColor Cyan
Write-Host "日志：$logPath"
Stop-Transcript | Out-Null
if ($script:fail -gt 0) { exit 1 }
