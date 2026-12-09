param(
    [string]$Task = "assembleRelease",
    [string]$Variant = "release"
)

$ErrorActionPreference = "Stop"
$Project = $PSScriptRoot
$OutDir = Join-Path $Project "build"
New-Item -ItemType Directory -Force -Path $OutDir | Out-Null

Push-Location $Project
try {
    Write-Host "== gradlew $Task =="
    & (Join-Path $Project "gradlew.bat") $Task --no-daemon --console=plain
    if ($LASTEXITCODE -ne 0) { throw "gradle $Task failed" }
} finally {
    Pop-Location
}

$apk = Join-Path $Project "app\build\outputs\apk\$Variant\app-$Variant.apk"
if (-not (Test-Path $apk)) { throw "apk not found: $apk" }

$version = (Select-String -Path (Join-Path $Project "app\build.gradle.kts") `
    -Pattern 'versionName\s*=\s*"([^"]+)"').Matches[0].Groups[1].Value
$target = Join-Path $OutDir "HyperStatus-$version.apk"
Copy-Item $apk $target -Force

Write-Host ""
Write-Host "APK: $target"
Write-Host ("size: {0:N2} MB" -f ((Get-Item $target).Length / 1MB))
