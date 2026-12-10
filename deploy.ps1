# 安装 HyperStatus 并授权，然后重启系统界面
#
# 用法：
#   .\deploy.ps1                      # 用 build/ 下最新 APK
#   .\deploy.ps1 -Apk path\to.apk
#
# 装完还需要在 LSPosed 里手动启用模块、勾选「系统界面」作用域。

param(
    [string]$Apk = "",
    [string]$Pkg = "btm.m.hyperstatus"
)

$ErrorActionPreference = "Stop"
$Root = $PSScriptRoot

if (-not $Apk) {
    $candidate = Get-ChildItem (Join-Path $Root "build") -Filter "HyperStatus-*.apk" `
        -ErrorAction SilentlyContinue | Sort-Object LastWriteTime -Descending | Select-Object -First 1
    if (-not $candidate) {
        throw "build/ 下没有 APK，先跑 .\build.ps1"
    }
    $Apk = $candidate.FullName
}

if (-not (Test-Path $Apk)) { throw "APK 不存在: $Apk" }

Write-Host "== 安装 =="
Write-Host "  $Apk"
adb install -r $Apk

Write-Host "== 授予写入权限 =="
adb shell pm grant $Pkg android.permission.WRITE_SECURE_SETTINGS

Write-Host "== 重启系统界面 =="
adb shell pkill -f com.android.systemui

Write-Host ""
Write-Host "完成。别忘了在 LSPosed 里启用模块并把作用域勾上「系统界面」。"
