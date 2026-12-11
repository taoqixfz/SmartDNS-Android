<#
.SYNOPSIS
    在本机构建 SmartDNS-Android 的 debug APK。

.DESCRIPTION
    机器上的默认 java 是 1.7，Android Studio 的 JBR 是 25，两者都不适合 Gradle 8.9，
    所以显式使用 C:\Users\taoqixfz\tools 下的 JDK 21 与 Gradle 8.9。

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File scripts\build-local.ps1
    powershell -ExecutionPolicy Bypass -File scripts\build-local.ps1 -Install
#>
param(
    [switch]$Install,
    [string]$ToolsRoot = "C:\Users\taoqixfz\tools"
)

$ErrorActionPreference = "Stop"

# ---- 定位 JDK 21 ----
$jdk = Get-ChildItem -LiteralPath (Join-Path $ToolsRoot "jdk21") -Directory -ErrorAction SilentlyContinue |
    Where-Object { $_.Name -like "jdk-21*" } | Select-Object -First 1
if (-not $jdk) { throw "找不到 JDK 21，请检查 $ToolsRoot\jdk21" }

# ---- 定位 Gradle ----
$gradleBat = Join-Path $ToolsRoot "gradle-8.9\bin\gradle.bat"
if (-not (Test-Path -LiteralPath $gradleBat)) {
    $candidate = Get-ChildItem -LiteralPath $ToolsRoot -Directory -ErrorAction SilentlyContinue |
        Where-Object { $_.Name -like "gradle-*" } | Sort-Object Name -Descending | Select-Object -First 1
    if ($candidate) { $gradleBat = Join-Path $candidate.FullName "bin\gradle.bat" }
}
if (-not (Test-Path -LiteralPath $gradleBat)) { throw "找不到 gradle.bat，请检查 $ToolsRoot\gradle-8.9" }

$env:JAVA_HOME = $jdk.FullName
$env:ANDROID_HOME = Join-Path $env:LOCALAPPDATA "Android\Sdk"
$env:ANDROID_SDK_ROOT = $env:ANDROID_HOME

$project = Split-Path -Parent $PSScriptRoot
Push-Location $project
try {
    Write-Host "JDK   : $env:JAVA_HOME"
    Write-Host "Gradle: $gradleBat"
    Write-Host "SDK   : $env:ANDROID_HOME"

    & $gradleBat assembleDebug --console=plain
    if ($LASTEXITCODE -ne 0) { throw "构建失败，退出码 $LASTEXITCODE" }

    $apk = Join-Path $project "app\build\outputs\apk\debug\app-debug.apk"
    $size = [math]::Round((Get-Item -LiteralPath $apk).Length / 1MB, 1)
    Write-Host "APK   : $apk ($size MB)"

    if ($Install) {
        $devices = (& adb devices) | Select-String -Pattern "\sdevice$"
        if (-not $devices) { throw "没有检测到已授权的设备，先插手机并打开 USB 调试" }
        & adb install -r $apk
        & adb shell am start -n "io.smartdns.android.debug/io.smartdns.android.ui.MainActivity"
    }
}
finally {
    Pop-Location
}
