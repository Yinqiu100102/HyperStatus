# 一键发布：创建 GitHub 仓库 -> 推送代码 -> 建 Release -> 上传 APK
#
# 用法：
#   .\tools\publish.ps1 -Token ghp_xxxxxxxxxxxx
#   .\tools\publish.ps1 -Token $env:GITHUB_TOKEN -Repo HyperStatus
#
# Token 需要 repo 权限（classic）或 Contents + Administration（fine-grained）。
# Token 只在本次进程内存里用，不写进任何文件。

param(
    [Parameter(Mandatory = $true)][string]$Token,
    [string]$Repo = "HyperStatus",
    [string]$Description = "LSPosed module: status bar beautification - hide status bar icons and the launcher gesture pill",
    [string]$Tag = "",
    [string]$Apk = "",
    [switch]$Private
)

$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $PSScriptRoot
$ApiBase = "https://api.github.com"
$Headers = @{
    Authorization          = "Bearer $Token"
    "X-GitHub-Api-Version" = "2022-11-28"
    Accept                 = "application/vnd.github+json"
    "User-Agent"           = "HyperStatus-publish"
}

function Invoke-Gh {
    param([string]$Method, [string]$Uri, $Body, [string]$ContentType = "application/json")
    $args = @{
        Method      = $Method
        Uri         = $Uri
        Headers     = $Headers
        ErrorAction = "Stop"
    }
    if ($Body -ne $null) {
        if ($Body -is [string]) {
            $args.Body = $Body
        } else {
            $args.Body = ($Body | ConvertTo-Json -Depth 10 -Compress)
        }
        $args.ContentType = $ContentType
    }
    Invoke-RestMethod @args
}

# ---------- 0. 版本信息 ----------
$gradle = Get-Content (Join-Path $Root "app\build.gradle.kts") -Raw
$version = [regex]::Match($gradle, 'versionName\s*=\s*"([^"]+)"').Groups[1].Value
if (-not $Tag) { $Tag = "v$version" }
Write-Host "version: $version   tag: $Tag"

if (-not $Apk) {
    $Apk = (Get-ChildItem (Join-Path $Root "build") -Filter "HyperStatus-*.apk" `
            -ErrorAction SilentlyContinue |
            Sort-Object LastWriteTime -Descending | Select-Object -First 1).FullName
}
if (-not $Apk -or -not (Test-Path $Apk)) {
    throw "找不到 APK，先跑 .\build.ps1"
}
Write-Host "apk: $Apk"

# ---------- 1. 当前用户 ----------
$me = Invoke-Gh GET "$ApiBase/user"
$Owner = $me.login
Write-Host "owner: $Owner"

# ---------- 2. 创建仓库（已存在则跳过）----------
$repoUri = "$ApiBase/repos/$Owner/$Repo"
$exists = $true
try { Invoke-Gh GET $repoUri | Out-Null } catch { $exists = $false }

if ($exists) {
    Write-Host "repo exists: $Owner/$Repo"
} else {
    Write-Host "creating repo..."
    $payload = @{
        name        = $Repo
        description = $Description
        private     = [bool]$Private
        has_issues  = $true
        has_wiki    = $false
    }
    Invoke-Gh POST "$ApiBase/user/repos" $payload | Out-Null
    Write-Host "created"
}

# ---------- 3. 推送代码 ----------
Push-Location $Root
try {
    $remoteUrl = "https://x-access-token:$Token@github.com/$Owner/$Repo.git"
    $hasOrigin = (git remote 2>$null) -contains "origin"
    if ($hasOrigin) {
        git remote set-url origin $remoteUrl
    } else {
        git remote add origin $remoteUrl
    }
    git branch -M main 2>$null

    Write-Host "pushing..."
    git push -u origin main --force
    if ($LASTEXITCODE -ne 0) { throw "git push failed" }
} finally {
    Pop-Location
}

# ---------- 4. 创建 Release ----------
$tagUri = "$ApiBase/repos/$Owner/$Repo/releases/tags/$Tag"
$release = $null
try {
    $release = Invoke-Gh GET $tagUri
    Write-Host "release exists: $Tag"
} catch {
    Write-Host "creating release $Tag..."
    $body = @{
        tag_name         = $Tag
        target_commitish = "main"
        name             = "HyperStatus $version"
        body             = "## HyperStatus $version`n`n状态栏界面美化的 LSPosed 模块：隐藏状态栏图标，并隐藏桌面手势小横条。`n`n### 安装`n1. 安装 APK`n2. LSPosed 启用模块，作用域勾选「系统界面」`n3. 重启系统界面`n`n包名 ``btm.m.hyperstatus``，签名与旧版一致可覆盖升级。"
        draft            = $false
        prerelease       = ($version -match 'rc|beta|alpha')
    }
    $release = Invoke-Gh POST "$ApiBase/repos/$Owner/$Repo/releases" $body
    Write-Host "release created"
}

# ---------- 5. 上传 APK ----------
$assetName = Split-Path $Apk -Leaf
$uploadBase = ($release.upload_url -split '\{')[0]
$uploadUri = "$uploadBase?name=$assetName"

Write-Host "uploading $assetName ..."
$bytes = [System.IO.File]::ReadAllBytes($Apk)
$uploadHeaders = $Headers.Clone()
$uploadHeaders["Content-Type"] = "application/vnd.android.package-archive"
$resp = Invoke-RestMethod -Method POST -Uri $uploadUri -Headers $uploadHeaders -Body $bytes
Write-Host "uploaded: $($resp.browser_download_url)"

Write-Host ""
Write-Host "==== 完成 ===="
Write-Host "repo:    https://github.com/$Owner/$Repo"
Write-Host "release: https://github.com/$Owner/$Repo/releases/tag/$Tag"
Write-Host "apk:     $($resp.browser_download_url)"
