<#
  让黑马原版登录页适配本项目的双 token 登录；只改 login.html 和 js\common.js，不改界面样式
  改之前会备份成 .bak；可重复执行。照 README 部署完页面后运行一次：
    powershell -ExecutionPolicy Bypass -File .\scripts\local\fix-login.ps1
#>
param([string]$NginxHome = "D:\nginx-1.18.0")

$Site = Join-Path $NginxHome "html\hmdp"
$Utf8 = New-Object System.Text.UTF8Encoding($false)

function Fail([string]$Message) {
    Write-Host "[失败] $Message" -ForegroundColor Red
    exit 1
}

# 逐条替换；任何一条找不到原文就整个文件不写，避免改一半
function Edit-Page([string]$Name, [string]$Done, [object[]]$Changes) {
    $path = Join-Path $Site $Name
    if (-not (Test-Path $path)) { Fail "找不到 $path" }
    $text = [System.IO.File]::ReadAllText($path)
    if ($text.Contains($Done)) { Write-Host "   $Name 已经改过，跳过"; return }
    foreach ($change in $Changes) {
        if (-not $text.Contains($change[0])) { Fail "$Name 和黑马原版不一致，没有修改。找不到：$($change[0])" }
        $text = $text.Replace($change[0], $change[1])
    }
    Copy-Item $path "$path.bak" -Force
    [System.IO.File]::WriteAllText($path, $text, $Utf8)
    Write-Host "   已修改 $Name（原文件备份为 $Name.bak）" -ForegroundColor Green
}

# 后端返回的是一组 token，分开保存；圆圈的 label 指向 readed，但勾选框缺这个 id，点了没反应
Edit-Page "login.html" "data.accessToken" @(
    , @('sessionStorage.setItem("token", data);', 'sessionStorage.setItem("token", data.accessToken); sessionStorage.setItem("refreshToken", data.refreshToken);')
    , @('<input type="radio" name="readed"', '<input type="radio" id="readed" name="readed"')
)

# 每次请求带上 refresh token；后端发现 access token 过期时会在响应头里返回新的，存下来
Edit-Page "js\common.js" "refresh-token" @(
    , @("if(token) config.headers['authorization'] = token", "if(token) config.headers['authorization'] = token; if(sessionStorage.getItem('refreshToken')) config.headers['refresh-token'] = sessionStorage.getItem('refreshToken')")
    , @("axios.interceptors.response.use(function (response) {", "axios.interceptors.response.use(function (response) { const renewed = response.headers['authorization']; if (renewed) { token = renewed.replace('Bearer ', ''); sessionStorage.setItem('token', token) }")
)

Write-Host "完成。浏览器按 Ctrl + F5 刷新后重新登录" -ForegroundColor Green
