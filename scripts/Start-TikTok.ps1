param(
    [string]$Device = '192.168.0.27:5555',
    [string]$AdbPath = $env:ADB_PATH,
    [string]$AppiumMain,
    [int]$AppiumPort = 4727,
    [switch]$InstallTools,
    [ValidateSet('adb','appium')][string]$Transport = 'adb'
)
$ErrorActionPreference = 'Stop'
$repo = Split-Path -Parent $PSScriptRoot
if (!$AdbPath) {
    $candidates = @((Join-Path $repo 'target\tiktok-sdk-modern\platform-tools\adb.exe'),
        'C:\Android\sdk\platform-tools\adb.exe', 'D:\AndroidEmulator\BlueStacks\ProgramFiles\HD-Adb.exe')
    $AdbPath = $candidates | Where-Object { Test-Path -LiteralPath $_ } | Select-Object -First 1
}
if (!$AdbPath -or !(Test-Path -LiteralPath $AdbPath)) { throw 'Set ADB_PATH to an existing adb.exe.' }
if (!$AppiumMain) { $AppiumMain = Join-Path $repo 'target\tiktok-tools\node_modules\appium\build\lib\main.js' }
if ($Transport -eq 'appium' -and !(Test-Path -LiteralPath $AppiumMain)) {
    if (!$InstallTools) { throw 'Appium 1.22.3 is missing. Re-run with -InstallTools or specify -AppiumMain.' }
    & npm.cmd install --prefix (Join-Path $repo 'target\tiktok-tools') appium@1.22.3 --no-audit --no-fund
    if ($LASTEXITCODE -ne 0) { throw 'Appium installation failed.' }
}
$sdk = $env:ANDROID_HOME
if (!$sdk -and (Split-Path -Leaf (Split-Path -Parent $AdbPath)) -eq 'platform-tools') {
    $sdk = Split-Path -Parent (Split-Path -Parent $AdbPath)
}
if (!$sdk) { throw 'Set ANDROID_HOME to an Android SDK containing platform-tools/adb.exe.' }
$env:ANDROID_HOME = $sdk
$env:ANDROID_SDK_ROOT = $sdk
$env:ADB_PATH = $AdbPath
$env:TIKTOK_SERIAL = $Device
$env:TIKTOK_APPIUM_URL = "http://127.0.0.1:$AppiumPort/wd/hub"
$env:TIKTOK_AUTOMATION_NAME = 'UiAutomator1'
$env:TIKTOK_TRANSPORT = $Transport
# The existing LAN portproxy points at local 5555; TikTok is the Pie64_1 instance on 5565.
if ($Device -eq '192.168.0.27:5555' -and (Test-Path 'D:\AndroidEmulator\BlueStacksData\bluestacks.conf')) {
    $localListener = Get-NetTCPConnection -State Listen -LocalPort 5555 -ErrorAction SilentlyContinue | Where-Object LocalAddress -eq '127.0.0.1'
    if (!$localListener -and (Get-NetTCPConnection -State Listen -LocalPort 5565 -ErrorAction SilentlyContinue)) {
        $node = (Get-Command node.exe -ErrorAction Stop).Source
        $bridge = Join-Path $PSScriptRoot 'tiktok\adb-loopback-bridge.cjs'
        New-Item -ItemType Directory -Path (Join-Path $repo 'logs') -Force | Out-Null
        Start-Process -FilePath $node -ArgumentList @(('"' + $bridge + '"')) -WindowStyle Hidden `
            -RedirectStandardOutput (Join-Path $repo 'logs\tiktok-adb-bridge.out.log') `
            -RedirectStandardError (Join-Path $repo 'logs\tiktok-adb-bridge.err.log') | Out-Null
    }
}
# 仅复用 ADB 服务；不 kill-server、不安装 UIA2 测试 APK、不重启模拟器。
$adbPort = if ($env:ADB_SERVER_PORT) { $env:ADB_SERVER_PORT } else { '5037' }
& $AdbPath -P $adbPort connect $Device
if ($LASTEXITCODE -ne 0) { throw 'ADB connect failed. Start BlueStacks and enable ADB first.' }
$state = & $AdbPath -P $adbPort -s $Device get-state
if ($LASTEXITCODE -ne 0 -or "$state".Trim() -ne 'device') { throw 'TikTok device is offline or unauthorized.' }
$api = & $AdbPath -P $adbPort -s $Device shell getprop ro.build.version.sdk
if ([int]"$api".Trim() -gt 28) { throw 'This safe bootstrap mode requires Android 9 or earlier. Do not auto-install UIA2 on this BlueStacks version.' }
$installed = & $AdbPath -P $adbPort -s $Device shell pm path com.zhiliaoapp.musically
if (!("$installed".Contains('package:'))) { throw 'TikTok com.zhiliaoapp.musically is not installed.' }
if ($Transport -eq 'adb') {
    Write-Host "TikTok ready: $Device; transport: native ADB; no Appium session required."
    Write-Host 'Start the backend in this PowerShell session to inherit TIKTOK_* settings.'
    return
}
try { $null = Invoke-RestMethod "$env:TIKTOK_APPIUM_URL/status" -TimeoutSec 2; $ready = $true } catch { $ready = $false }
if (!$ready) {
    $logs = Join-Path $repo 'logs'
    New-Item -ItemType Directory -Path $logs -Force | Out-Null
    $node = (Get-Command node.exe -ErrorAction Stop).Source
    Start-Process -FilePath $node -ArgumentList @(('"' + $AppiumMain + '"'), '--address', '127.0.0.1', '--port', "$AppiumPort") `
        -WorkingDirectory $repo -WindowStyle Hidden -RedirectStandardOutput (Join-Path $logs 'tiktok-appium.out.log') `
        -RedirectStandardError (Join-Path $logs 'tiktok-appium.err.log') | Out-Null
    for ($attempt = 0; $attempt -lt 20; $attempt++) {
        try { $null = Invoke-RestMethod "$env:TIKTOK_APPIUM_URL/status" -TimeoutSec 1; $ready = $true; break } catch { Start-Sleep -Milliseconds 500 }
    }
    if (!$ready) { throw 'TikTok Appium failed to start. See logs/tiktok-appium.err.log.' }
}
Write-Host "TikTok ready: $Device; Appium: $env:TIKTOK_APPIUM_URL; ADB server: $adbPort"
Write-Host 'Open TikTok and log in manually before submitting account-search tasks.'
Write-Host 'Run the backend in this PowerShell session to inherit TIKTOK_* settings. Existing Douyin settings are unchanged.'
