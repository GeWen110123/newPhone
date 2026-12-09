#requires -Version 5.1
<#
    抖音在雷电模拟器上的稳定性诊断：重启客户机 → 冷启动抖音 → 连续采样。

    用途：判断「抖音在 houdini 上崩溃」是会话劣化（重启可缓解）还是必然复现。
    全过程在同一个进程内完成，避免 adb server 被反复回收导致 device offline。

    用法：
        ./scripts/diag-douyin-stability.ps1                 # 重启 + 观察 120 秒
        ./scripts/diag-douyin-stability.ps1 -Seconds 180 -NoReboot
#>
param(
    [ValidateRange(1, 65535)][int]$AdbServerPort = 5037,
    [string]$Serial = 'emulator-5554',
    [string]$SdkPath = 'D:\D3SereinLab\sdk-win',
    [string]$Package = 'com.ss.android.ugc.aweme',
    [string]$Activity = '.main.MainActivity',
    [int]$Seconds = 120,
    [switch]$NoReboot
)

$ErrorActionPreference = 'Stop'
$adb = Join-Path $SdkPath 'platform-tools\adb.exe'
if (!(Test-Path -LiteralPath $adb)) { throw "找不到 adb.exe: $adb" }

# adb 会把 "daemon not running" 之类的提示写到 stderr，在 Stop 模式下会被当成终止错误，
# 这里临时放宽，只按退出码/输出文本判断结果。
function Invoke-Adb {
    param([string[]]$Arguments)
    $previous = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try { $out = & $adb -P $AdbServerPort @Arguments 2>&1 } finally { $ErrorActionPreference = $previous }
    return ($out | Out-String).Trim()
}

$null = Invoke-Adb @('start-server')

if (!$NoReboot) {
    $null = Invoke-Adb @('connect', '127.0.0.1:5555')
    Write-Host '重启客户机系统（不是快照恢复）…'
    $null = Invoke-Adb @('-s', $Serial, 'reboot')
    Start-Sleep -Seconds 5
    $ready = $false
    for ($i = 0; $i -lt 60; $i++) {
        $null = Invoke-Adb @('connect', '127.0.0.1:5555')
        $boot = Invoke-Adb @('-s', $Serial, 'shell', 'getprop', 'sys.boot_completed')
        if ($boot -eq '1') { $ready = $true; break }
        Start-Sleep -Seconds 3
    }
    if (!$ready) { throw '客户机重启后 3 分钟内没有 boot_completed=1' }
    Write-Host '客户机已启动完成。'
    # 重启后系统托管的「应用商店」可能被重新启用，重新压制一次悬浮广告。
    $null = Invoke-Adb @('-s', $Serial, 'shell', 'pm', 'disable-user', '--user', '0', 'com.android.flysilkworm')
    $null = Invoke-Adb @('-s', $Serial, 'shell', 'appops', 'set', 'com.android.flysilkworm', 'SYSTEM_ALERT_WINDOW', 'deny')
}

$null = Invoke-Adb @('-s', $Serial, 'logcat', '-c')
$null = Invoke-Adb @('-s', $Serial, 'shell', 'am', 'force-stop', $Package)
Start-Sleep -Seconds 3
$null = Invoke-Adb @('-s', $Serial, 'shell', 'am', 'start', '-n', "$Package/$Activity")
Write-Host "已冷启动 $Package，开始采样 $Seconds 秒…"

$crashes = 0
$lastPid = ''
for ($elapsed = 10; $elapsed -le $Seconds; $elapsed += 10) {
    Start-Sleep -Seconds 10
    $procId = Invoke-Adb @('-s', $Serial, 'shell', 'pidof', $Package)
    $focus = Invoke-Adb @('-s', $Serial, 'shell', 'dumpsys', 'window', '|', 'grep', 'mCurrentFocus')
    $focusName = ($focus -replace '.*u0\s+', '').Trim()
    if (!$procId) {
        $crashes++
        Write-Host ("t={0,3}s  进程已消失（崩溃或被杀）  焦点={1}" -f $elapsed, $focusName)
        break
    }
    if ($lastPid -and $procId -ne $lastPid) {
        Write-Host ("t={0,3}s  进程重启 pid {1} -> {2}" -f $elapsed, $lastPid, $procId)
        $crashes++
    }
    $lastPid = $procId
    Write-Host ("t={0,3}s  pid={1}  焦点={2}" -f $elapsed, $procId, $focusName)
}

$crashLog = Invoke-Adb @('-s', $Serial, 'logcat', '-b', 'crash', '-d', '-t', '60')
$fatal = @($crashLog -split "`n" | Where-Object { $_ -match 'Fatal signal|name:' })
if ($fatal.Count) {
    Write-Host '--- 崩溃记录 ---'
    $fatal | ForEach-Object { Write-Host $_ }
} else {
    Write-Host '--- 采样期间无 SIGSEGV ---'
}
Write-Host ("结论：采样 {0} 秒内进程丢失/重启 {1} 次。" -f $Seconds, $crashes)
