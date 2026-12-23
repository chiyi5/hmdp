<#
  M4 前端与 Nginx 部署（本地演示）v2：
  1. 把 frontend\hmdp\*.html 复制到 Nginx 的 html\hmdp；
  2. 找到 listen 8080 的 server 块，在块内插入 /api/agent/chat 的 SSE location；
  3. 先用 nginx -t 校验，失败会自动回滚最近一次备份；
  4. 校验通过才 reload。

  可自动修复上一次插入位置错误（location 被放到 server 外）的情况。

  用法：
    powershell -ExecutionPolicy Bypass -File .\scripts\apply-m4-nginx.ps1
    powershell -ExecutionPolicy Bypass -File .\scripts\apply-m4-nginx.ps1 -NginxHome "D:\nginx"
#>
param(
    [string]$NginxHome = $(if ($env:NGINX_HOME) { $env:NGINX_HOME } else { "D:\BaiduNetdiskDownload\nginx-1.18.0" })
)

$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $PSScriptRoot

$NginxExe = Join-Path $NginxHome "nginx.exe"
$Conf = Join-Path $NginxHome "conf\nginx.conf"
$HtmlDir = Join-Path $NginxHome "html\hmdp"
$Frontend = Join-Path $Root "frontend\hmdp"
$Marker = "/api/agent/chat"

if (-not (Test-Path $NginxExe)) { throw "未找到 Nginx：$NginxExe（可用 -NginxHome 指定）" }
if (-not (Test-Path $Conf)) { throw "未找到 nginx.conf：$Conf" }
if (-not (Test-Path $Frontend)) { throw "未找到前端目录：$Frontend" }

function Test-NginxConfig {
    $oldErr = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    $output = & $NginxExe -p "$NginxHome\" -c "conf\nginx.conf" -t 2>&1 | Out-String
    $code = $LASTEXITCODE
    $ErrorActionPreference = $oldErr
    return [pscustomobject]@{ Code = $code; Output = $output }
}

function Get-ServerBlocks([string]$Text) {
    $blocks = @()
    foreach ($match in [regex]::Matches($Text, 'server\s*\{', [System.Text.RegularExpressions.RegexOptions]::IgnoreCase)) {
        $open = $Text.IndexOf('{', $match.Index)
        if ($open -lt 0) { continue }
        $depth = 0
        $i = $open
        while ($i -lt $Text.Length) {
            $ch = $Text[$i]
            if ($ch -eq '#') {
                while ($i -lt $Text.Length -and $Text[$i] -ne "`n") { $i++ }
                continue
            }
            if ($ch -eq '{') { $depth++ }
            elseif ($ch -eq '}') {
                $depth--
                if ($depth -eq 0) { break }
            }
            $i++
        }
        if ($depth -eq 0 -and $i -gt $open) {
            $blocks += [pscustomobject]@{
                Start   = $match.Index
                Open    = $open
                Close   = $i
                Content = $Text.Substring($open, $i - $open + 1)
            }
        }
    }
    return $blocks
}

function Get-InsertIndex([string]$Text) {
    $blocks = Get-ServerBlocks $Text
    if ($blocks.Count -eq 0) { return -1 }
    $target = $blocks | Where-Object { $_.Content -match 'listen\s+[^;]*8080' } | Select-Object -First 1
    if (-not $target) { $target = $blocks[0] }
    return $target.Close
}

# 1) 复制前端静态文件
New-Item -ItemType Directory -Force -Path $HtmlDir | Out-Null
Get-ChildItem $Frontend -Filter *.html | ForEach-Object {
    Copy-Item $_.FullName (Join-Path $HtmlDir $_.Name) -Force
    Write-Host "   已复制 $($_.Name) -> $HtmlDir"
}

$confText = [System.IO.File]::ReadAllText($Conf)

# 2) 如果上次插入导致配置非法，自动回滚到最近一个不含 marker 的备份
if ($confText -match [regex]::Escape($Marker)) {
    $test = Test-NginxConfig
    if ($test.Code -eq 0) {
        Write-Host "   nginx.conf 已包含合法的 $Marker 配置，跳过插入"
    }
    else {
        Write-Host "   检测到现有 SSE 配置非法，尝试回滚最近备份 ..." -ForegroundColor Yellow
        $backup = Get-ChildItem "$Conf.bak-m4-*" -ErrorAction SilentlyContinue |
            Sort-Object LastWriteTime -Descending |
            Where-Object { -not ((Get-Content $_.FullName -Raw) -match [regex]::Escape($Marker)) } |
            Select-Object -First 1
        if (-not $backup) { throw "配置非法且找不到可用备份，请手动恢复 $Conf：$($test.Output)" }
        Copy-Item $backup.FullName $Conf -Force
        $confText = [System.IO.File]::ReadAllText($Conf)
        Write-Host "   已回滚：$($backup.Name)" -ForegroundColor Yellow
    }
}

if (-not ($confText -match [regex]::Escape($Marker))) {
    $backup = "$Conf.bak-m4-" + (Get-Date -Format "yyyyMMddHHmmss")
    Copy-Item $Conf $backup -Force
    Write-Host "   已备份 nginx.conf -> $backup"

    $snippet = @'
    # M4/M6 Agent SSE：关闭缓冲（覆盖 /api/agent/chat 与 /api/agent/chat/resume）
    location ^~ /api/agent/chat {
        rewrite ^/api/(.*)$ /$1 break;
        proxy_pass http://127.0.0.1:8081;

        proxy_http_version 1.1;
        proxy_set_header Connection "";
        proxy_set_header Host              $host;
        proxy_set_header X-Real-IP         $remote_addr;
        proxy_set_header X-Forwarded-For   $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;
        proxy_set_header X-Trace-Id        $request_id;

        proxy_buffering off;
        proxy_cache off;
        proxy_read_timeout 300s;
        proxy_send_timeout 300s;
        add_header Cache-Control "no-cache";
        add_header X-Accel-Buffering "no";
    }

'@

    $insertAt = Get-InsertIndex $confText
    if ($insertAt -lt 0) {
        Write-Host "---- nginx.conf 前 80 行（排查用）----" -ForegroundColor Yellow
        (Get-Content $Conf -TotalCount 80) | ForEach-Object { Write-Host $_ }
        throw "找不到 server { } 块，无法安全插入；请把上面的配置贴出来或参考 infra\nginx\hmdp-agent-sse.conf 手动添加"
    }
    $newText = $confText.Substring(0, $insertAt) + "`r`n" + $snippet + $confText.Substring($insertAt)
    $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
    [System.IO.File]::WriteAllText($Conf, $newText, $utf8NoBom)
    Write-Host "   已在 server 块内插入 $Marker 的 SSE location"
}

# 3) 配置校验：失败自动恢复最近备份
$test = Test-NginxConfig
if ($test.Code -ne 0) {
    Write-Host $test.Output -ForegroundColor Red
    $backup = Get-ChildItem "$Conf.bak-m4-*" -ErrorAction SilentlyContinue |
        Sort-Object LastWriteTime -Descending | Select-Object -First 1
    if ($backup) {
        Copy-Item $backup.FullName $Conf -Force
        Write-Host "   配置校验失败，已恢复备份：$($backup.Name)" -ForegroundColor Yellow
    }
    throw "nginx -t 未通过，已回滚。请根据上面的错误手动调整（参考 infra\nginx\hmdp-agent-sse.conf）"
}
Write-Host "   nginx -t 校验通过"

$oldErr = $ErrorActionPreference
$ErrorActionPreference = "Continue"
& $NginxExe -p "$NginxHome\" -c "conf\nginx.conf" -s reload 2>&1 | Out-Null
$reloadCode = $LASTEXITCODE
$ErrorActionPreference = $oldErr
if ($reloadCode -ne 0) {
    Write-Warning "Nginx reload 失败（exit=$reloadCode），请检查配置：$Conf"
} else {
    Write-Host "   Nginx 已重载" -ForegroundColor Green
}
Write-Host "   聊天页： http://localhost:8080/chat.html" -ForegroundColor Green
