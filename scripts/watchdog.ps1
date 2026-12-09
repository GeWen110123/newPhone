#requires -Version 5.1
<#
    采集链路守护进程（配合 start-crawl.ps1 -Watch 使用）。

    它只做四件"环境级"的事，绝不改动业务数据和后端进程：
      1. 保住 ADB：5037 没监听就 start-server；设备 offline 就重连，连续失败才报错；
      2. 保住 Appium：4725 没监听或 /status 连续无响应就杀掉重启；
      3. 压住广告：雷电应用商店 com.android.flysilkworm 被重新启用时再次禁用
         （它弹出的悬浮广告会抢焦点，让 Appium 看不到「首页」）；
      4. 清掉抖音崩溃弹窗：出现「屡次停止运行」时点「关闭应用」，避免弹窗一直占屏。

    用法：
        ./scripts/watchdog.ps1                       # 前台运行，Ctrl+C 停止
        ./scripts/watchdog.ps1 -LogPath logs\wd.log  # 写日志文件

    注意：不要在没有确认的情况下让它重启模拟器——重启会打断正在跑的任务，
    因此这里只在 ADB 持续 offline 时记录明确提示，交由人工处理。
#>
param(
    [ValidateRange(1, 65535)][int]$AdbServerPort = 5037,
    [ValidateRange(1, 65535)][int]$AppiumPort = 4725,
    [string]$Serial = 'emulator-5554',
    [string]$SdkPath = 'D:\D3SereinLab\sdk-win',
    [string]$AppiumHome = 'D:\D3SereinLab\tools\appium',
    [string]$AppiumEntry = 'D:\D3SereinLab\tools\appium\node_modules\appium\build\lib\main.js',
    [string]$AppiumLauncher = (Join-Path $PSScriptRoot 'appium-keepalive.js'),
    [string]$AdPackage = 'com.android.flysilkworm',
    [string]$Package = 'com.ss.android.ugc.aweme',
    [string]$LDPlayerHome = 'C:\leidian\LDPlayer9',
    [int]$InstanceIndex = 0,
    [int]$IntervalSeconds = 20,
    [string]$LogPath
)

$ErrorActionPreference = 'Continue'
$adb = Join-Path $SdkPath 'platform-tools\adb.exe'
$ldconsole = Join-Path $LDPlayerHome 'ldconsole.exe'
$localAdbPort = if ($Serial -match ':(\d+)$') { $Matches[1] } else { '5555' }
$script:appiumFailures = 0
$script:adbFailures = 0
$script:windowFailures = 0
$script:lastEmulatorRestart = [DateTime]::MinValue

# PowerShell 的环境变量字典大小写不敏感：若同时存在 HTTPS_PROXY 与 https_proxy
# （Clash/v2ray 一类代理工具常这么设），Start-Process 复制环境时会抛
# 「已添加项。字典中的关键字:"HTTPS_PROXY"所添加的关键字:"https_proxy"」，
# 表现是子进程静默起不来、stdout/stderr 全空——2026-12-03 就是它让 watchdog
# 每 20 秒报一次「Appium 启动超时」，实际 Appium 根本没被启动。
# 本机访问雷电模拟器与 Appium 都不需要代理，这里在启动时统一清掉，
# 比"失败后重试"更可靠（探针的 Start-Process 同样受此影响）。
foreach ($proxyName in @('HTTP_PROXY', 'HTTPS_PROXY', 'ALL_PROXY', 'NO_PROXY',
                         'http_proxy', 'https_proxy', 'all_proxy', 'no_proxy')) {
    if (Test-Path -LiteralPath "Env:$proxyName") {
        [Environment]::SetEnvironmentVariable($proxyName, $null, 'Process')
    }
}

function Write-Log {
    param([string]$Text, [string]$Level = 'INFO')
    $line = '{0} [{1}] {2}' -f (Get-Date -Format 'yyyy-MM-dd HH:mm:ss'), $Level, $Text
    Write-Host $line
    if ($LogPath) { Add-Content -LiteralPath $LogPath -Value $line -Encoding UTF8 }
}

function Invoke-Adb {
    param([string[]]$Arguments)
    $previous = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try { $out = & $adb -P $AdbServerPort @Arguments 2>&1 } finally { $ErrorActionPreference = $previous }
    return ($out | Out-String).Trim()
}

function Test-Port {
    param([int]$Port)
    return @(Get-NetTCPConnection -State Listen -LocalPort $Port -ErrorAction SilentlyContinue).Count -gt 0
}

function Ensure-Adb {
    if (!(Test-Port -Port $AdbServerPort)) {
        Write-Log "adb server 未运行，重新启动（端口 $AdbServerPort）"
        $null = Invoke-Adb @('start-server')
    }
    $state = Invoke-Adb @('-s', $Serial, 'get-state')
    if ($state -eq 'device') { $script:adbFailures = 0; return $true }

    $localPort = ($Serial -replace '^.*:', '')
    if (-not $localPort -or $localPort -eq $Serial) { $localPort = '5555' }
    $null = Invoke-Adb @('connect', "127.0.0.1:$localPort")
    Start-Sleep -Seconds 2
    $state = Invoke-Adb @('-s', $Serial, 'get-state')
    if ($state -eq 'device') { $script:adbFailures = 0; return $true }

    $script:adbFailures++
    Write-Log "设备不可用（第 $($script:adbFailures) 次）：$state" 'WARN'
    if ($script:adbFailures -ge 5) {
        Write-Log 'ADB 连续 5 次不可用：请检查雷电实例是否还在运行、5555 端口是否被占用；必要时重启模拟器。' 'ERROR'
        $script:adbFailures = 0
    }
    return $false
}

function Test-GuestResponsive {
    # 「客户机还能不能干活」探针。
    #
    # 只看 adb shell 通不通并不够：窗口服务卡死时 `adb shell echo` 依然 60 毫秒返回，
    # 但 `dumpsys window` 十几秒都返回不了内容，随后 Appium 建会话要执行的
    # `adb shell settings delete global hidden_api_policy...` 就会 60 秒超时，
    # 全链路随即变红。所以这里以 dumpsys window 能否在 20 秒内产出 mCurrentFocus 作为判据。
    #
    # 返回值三态很重要：$true 正常、$false 确实无响应、$null 探针自己没跑起来。
    # 探针失败绝不能当成「设备卡死」——那会误触发重启模拟器（踩过：Start-Process 因
    # 环境里 HTTPS_PROXY/https_proxy 重名直接抛错，被 catch 吞掉后误判成设备卡死）。
    $outFile = Join-Path $env:TEMP "wd-window-$PID.txt"
    $errFile = Join-Path $env:TEMP "wd-window-err-$PID.txt"
    try {
        $p = Start-DetachedProcess -FilePath $adb -WorkingDirectory $env:TEMP -ArgumentList @(
            '-P', "$AdbServerPort", '-s', $Serial, 'shell', 'dumpsys', 'window'
        ) -OutFile $outFile -ErrFile $errFile
        if (!$p) { return $null }
        if (-not $p.WaitForExit(20000)) {
            try { $p.Kill() } catch { }
            return $false
        }
        $text = Get-Content -LiteralPath $outFile -Raw -ErrorAction SilentlyContinue
        if ([string]::IsNullOrWhiteSpace($text)) { return $false }
        return [bool]($text -match 'mCurrentFocus')
    } catch {
        return $null
    } finally {
        Remove-Item -LiteralPath $outFile -Force -ErrorAction SilentlyContinue
        Remove-Item -LiteralPath $errFile -Force -ErrorAction SilentlyContinue
    }
}

function Restart-EmulatorInstance {
    # 窗口服务卡死后唯一有效的恢复手段就是重启实例：客户机已经卡住时 `adb reboot`
    # 往往再也起不来（一直 offline），必须让 ldconsole 把整个虚拟机重来一遍。
    # 冷却 15 分钟，避免坏环境下无限重启；重启后 Appium 的 adb 转发全部失效，直接杀掉重建。
    if (((Get-Date) - $script:lastEmulatorRestart).TotalMinutes -lt 15) {
        Write-Log '客户机仍无响应，但距上次重启不足 15 分钟，先不重复重启' 'WARN'
        return
    }
    if (!(Test-Path -LiteralPath $ldconsole)) {
        Write-Log "找不到 ldconsole.exe：$ldconsole（用 -LDPlayerHome 指定雷电目录）" 'ERROR'
        return
    }
    Write-Log "客户机窗口服务连续无响应，重启模拟器实例 $InstanceIndex" 'ERROR'
    $script:lastEmulatorRestart = Get-Date
    $null = & $ldconsole quit --index $InstanceIndex 2>&1
    Start-Sleep -Seconds 10
    $null = & $ldconsole launch --index $InstanceIndex 2>&1

    $ready = $false
    for ($attempt = 0; $attempt -lt 100; $attempt++) {
        Start-Sleep -Seconds 3
        if (Test-Port -Port $AdbServerPort) { $null = Invoke-Adb @('connect', "127.0.0.1:$localAdbPort") }
        $state = Invoke-Adb @('-s', $Serial, 'get-state')
        if ($state -ne 'device') { continue }
        $boot = Invoke-Adb @('-s', $Serial, 'shell', 'getprop', 'sys.boot_completed')
        if ($boot -eq '1') { $ready = $true; break }
    }
    if ($ready) { Write-Log '模拟器已重启完成' } else { Write-Log '模拟器重启后仍未就绪，请人工检查' 'ERROR' }

    # 实例换了，Appium 指向旧虚拟机的 uiautomator2 转发(8200)已作废，杀掉让它重建
    $conn = Get-NetTCPConnection -State Listen -LocalPort $AppiumPort -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($conn) {
        $proc = Get-Process -Id $conn.OwningProcess -ErrorAction SilentlyContinue
        if ($proc -and $proc.ProcessName -eq 'node') {
            Stop-Process -Id $proc.Id -Force -ErrorAction SilentlyContinue
            Write-Log "已结束旧 Appium（PID=$($proc.Id)），下一轮用保活启动器重建" 'WARN'
        }
    }
    Suppress-LauncherAds
    $script:windowFailures = 0
    $script:adbFailures = 0
}

function Reset-Uiautomator2 {
    # 设备端 uiautomator2 服务（adb 转发端口 8200）卡死后，Appium 的后续会话会继续复用
    # 这个死进程，表现就是 //xxx 查找类命令 240 秒超时、最终把会话拖垮。
    # 重启 Appium 之前先停掉它，下次建会话会重新拉起一个干净的。
    # 只能在确认没有会话在跑时调用（本函数只在 Appium 已死、即将重启时调用）。
    foreach ($pkg in @('io.appium.uiautomator2.server', 'io.appium.uiautomator2.server.test')) {
        $null = Invoke-Adb @('-s', $Serial, 'shell', 'am', 'force-stop', $pkg)
    }
    $null = Invoke-Adb @('-s', $Serial, 'forward', '--remove', 'tcp:8200')
    Write-Log '已重置设备端 uiautomator2 服务'
}

function Start-DetachedProcess {
    # Start-Process 会先把当前环境变量复制给新进程。若环境里同时存在 HTTPS_PROXY 和
    # https_proxy（Clash/v2ray 一类代理工具常这么设），复制时大小写撞车，直接抛
    # 「字典中的关键字:“HTTPS_PROXY”所添加的关键字:“https_proxy”」——
    # 表现就是 Appium 静默起不来、stdout/stderr 全空，看起来像端口问题其实不是。
    # 这里清掉代理变量后重试一次（连本机雷电模拟器本来也不该走代理）。
    param(
        [string]$FilePath,
        [string]$WorkingDirectory,
        [string[]]$ArgumentList,
        [string]$OutFile,
        [string]$ErrFile
    )
    $startArgs = @{
        FilePath               = $FilePath
        WindowStyle            = 'Hidden'
        PassThru               = $true
        WorkingDirectory       = $WorkingDirectory
        ArgumentList           = $ArgumentList
        RedirectStandardOutput = $OutFile
        RedirectStandardError  = $ErrFile
    }
    try {
        return Start-Process @startArgs
    } catch {
        Write-Log "启动进程失败（$($_.Exception.Message)），清理代理变量后重试" 'WARN'
        # 大小写两种写法都要清：字典冲突是"大 key 已存在、再加小 key"触发，
        # 只删大写仍可能被其它别名组合撞上。
        foreach ($name in @('HTTP_PROXY', 'HTTPS_PROXY', 'ALL_PROXY', 'NO_PROXY',
                            'http_proxy', 'https_proxy', 'all_proxy', 'no_proxy')) {
            [Environment]::SetEnvironmentVariable($name, $null, 'Process')
        }
        return Start-Process @startArgs
    }
}

function Ensure-Appium {
    if (Test-Port -Port $AppiumPort) {
        try {
            $status = Invoke-RestMethod "http://127.0.0.1:$AppiumPort/wd/hub/status" -TimeoutSec 5
            if ($status.value.build.version) { $script:appiumFailures = 0; return $true }
        } catch { }
        $script:appiumFailures++
        Write-Log "Appium 端口有监听但 /status 无响应（第 $($script:appiumFailures) 次）" 'WARN'
        if ($script:appiumFailures -lt 2) { return $false }

        $conn = Get-NetTCPConnection -State Listen -LocalPort $AppiumPort -ErrorAction SilentlyContinue | Select-Object -First 1
        if ($conn) {
            $proc = Get-Process -Id $conn.OwningProcess -ErrorAction SilentlyContinue
            if ($proc -and $proc.ProcessName -eq 'node') {
                Stop-Process -Id $proc.Id -Force -ErrorAction SilentlyContinue
                Write-Log "已结束假死的 Appium node 进程 PID=$($proc.Id)" 'WARN'
            }
        }
    }

    # 优先走保活启动器：Appium 1.22.3 没有 uncaughtException 兜底，会话清理阶段的
    # adb 超时会直接把它整个进程打掉。启动器接管了异常，能扛住这类崩溃继续服务。
    # 启动器靠 APPIUM_HOME 找 main.js，目录推算不对时退回直接起 main.js（少保活但要能跑）。
    $entry = $AppiumEntry
    if ((Test-Path -LiteralPath $AppiumLauncher) -and
        (Test-Path -LiteralPath (Join-Path $AppiumHome 'node_modules\appium\build\lib\main.js'))) {
        $entry = $AppiumLauncher
    }
    if (!(Test-Path -LiteralPath $entry)) {
        Write-Log "找不到 Appium 入口：$entry" 'ERROR'
        return $false
    }
    # 优先用系统安装的 node：Appium 1.22.3 比较老，用工作区自带的新版 node 容易出兼容问题
    $node = @('C:\Program Files\nodejs\node.exe', 'C:\Program Files (x86)\nodejs\node.exe') |
        Where-Object { Test-Path -LiteralPath $_ } | Select-Object -First 1
    if (!$node) { $node = (Get-Command node.exe -ErrorAction SilentlyContinue).Source }
    if (!$node) { Write-Log '找不到 node.exe，无法启动 Appium' 'ERROR'; return $false }

    Reset-Uiautomator2
    $env:ANDROID_HOME = $SdkPath
    $env:ANDROID_SDK_ROOT = $SdkPath
    $env:ADB_SERVER_PORT = "$AdbServerPort"
    $env:ANDROID_ADB_SERVER_PORT = "$AdbServerPort"
    $env:APPIUM_HOME = $AppiumHome
    $workDir = if (Test-Path -LiteralPath $AppiumHome) { $AppiumHome } else { $PSScriptRoot }
    $null = Start-DetachedProcess -FilePath $node -WorkingDirectory $workDir -ArgumentList @(
        ('"' + $entry + '"'), '--address', '127.0.0.1', '--port', "$AppiumPort", '--log-timestamp'
    ) -OutFile (Join-Path $env:TEMP "appium-$AppiumPort.out.log") -ErrFile (Join-Path $env:TEMP "appium-$AppiumPort.err.log")

    for ($attempt = 0; $attempt -lt 30; $attempt++) {
        Start-Sleep -Seconds 1
        try {
            $status = Invoke-RestMethod "http://127.0.0.1:$AppiumPort/wd/hub/status" -TimeoutSec 2
            if ($status.value.build.version) {
                Write-Log "Appium 已启动（$($status.value.build.version)）"
                $script:appiumFailures = 0
                return $true
            }
        } catch { }
    }
    Write-Log 'Appium 启动超时' 'ERROR'
    return $false
}

function Suppress-LauncherAds {
    $disabled = Invoke-Adb @('-s', $Serial, 'shell', 'pm', 'list', 'packages', '-d')
    if ($disabled -notmatch [regex]::Escape($AdPackage)) {
        $result = Invoke-Adb @('-s', $Serial, 'shell', 'pm', 'disable-user', '--user', '0', $AdPackage)
        Write-Log "雷电广告包被重新启用，已再次禁用：$result" 'WARN'
        $null = Invoke-Adb @('-s', $Serial, 'shell', 'appops', 'set', $AdPackage, 'SYSTEM_ALERT_WINDOW', 'deny')
    }
}

function Close-CrashDialog {
    # 抖音崩溃后系统会弹「抖音屡次停止运行」，其中「关闭应用」可安全点击；
    # 绝不能点「应用信息」，否则会跳进系统设置页把采集彻底打断。
    $windows = Invoke-Adb @('-s', $Serial, 'shell', 'dumpsys', 'window', 'windows')
    if ($windows -notmatch 'aerr_close|Application Error') { return }
    Write-Log '检测到应用崩溃弹窗，强制停止应用以清除弹窗' 'WARN'
    $null = Invoke-Adb @('-s', $Serial, 'shell', 'am', 'force-stop', $Package)
}

Write-Log "守护启动：serial=$Serial adbPort=$AdbServerPort appiumPort=$AppiumPort interval=${IntervalSeconds}s"
$lastHeartbeat = [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
while ($true) {
    $adbOk = Ensure-Adb
    if ($adbOk) {
        $probe = Test-GuestResponsive
        if ($null -eq $probe) {
            # 探针本身没跑起来（不是设备问题），不计入熔断，避免误重启模拟器
            Write-Log '窗口服务探针未能执行，跳过本轮设备判定' 'WARN'
        } elseif ($probe) {
            if ($script:windowFailures -gt 0) {
                Write-Log "客户机窗口服务已恢复（此前连续 $($script:windowFailures) 次无响应）"
            }
            $script:windowFailures = 0
            $null = Ensure-Appium
            Suppress-LauncherAds
            Close-CrashDialog
        } else {
            # 客户机卡死时先别碰 Appium：设备不响应，重启 Appium 也只是白白多一次失败。
            $script:windowFailures++
            Write-Log "客户机窗口服务无响应（第 $($script:windowFailures) 次）" 'WARN'
            if ($script:windowFailures -ge 3) { Restart-EmulatorInstance }
        }
    }
    $nowSeconds = [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
    if ($nowSeconds - $lastHeartbeat -ge 300) {
        $lastHeartbeat = $nowSeconds
        $douyin = Invoke-Adb @('-s', $Serial, 'shell', 'pidof', $Package)
        $appiumUp = if (Test-Port -Port $AppiumPort) { 'up' } else { 'down' }
        $douyinText = if ($douyin) { $douyin } else { '未运行' }
        Write-Log "心跳：adb=$adbOk appium=$appiumUp 抖音进程=$douyinText"
    }
    Start-Sleep -Seconds $IntervalSeconds
}
