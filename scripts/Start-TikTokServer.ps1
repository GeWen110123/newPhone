param(
    [string]$Device='192.168.0.27:5555',
    [string]$AdbPath=$env:ADB_PATH,
    [string]$JavaHome=$env:JAVA_HOME,
    [string]$OutputRoot='D:/douyin_output',
    [string]$Ffmpeg='D:/douyin_output/ffmpeg/bin/ffmpeg.exe',
    [string]$Ffprobe='D:/douyin_output/ffmpeg/bin/ffprobe.exe',
    [string]$Jar='target/tiktok-release/phone.jar',
    [long]$TaskId=0,
    [switch]$CleanSample,
    [switch]$CheckOnly
)
$ErrorActionPreference='Stop'
$repo=Split-Path -Parent $PSScriptRoot
if(!$AdbPath) { $AdbPath=Join-Path $repo 'target/tiktok-sdk-modern/platform-tools/adb.exe' }
if(!$JavaHome) { $JavaHome='C:/Program Files/Java/jdk-21' }
foreach($file in @($AdbPath,(Join-Path $JavaHome 'bin/java.exe'),$Ffmpeg,$Ffprobe)) {
    if(!(Test-Path -LiteralPath $file)) { throw "Required TikTok runtime file is missing: $file" }
}
$env:JAVA_HOME=$JavaHome; $env:ADB_PATH=$AdbPath
$env:TIKTOK_SERIAL=$Device; $env:TIKTOK_TRANSPORT='adb'; $env:TIKTOK_APP_PACKAGE='com.zhiliaoapp.musically'
$env:DOUYIN_OUTPUT=$OutputRoot; $env:FFMPEG_PATH=$Ffmpeg; $env:FFPROBE_PATH=$Ffprobe
$env:TIKTOK_COMMENT_LIMIT='2000'; $env:TIKTOK_COMMENT_PROFILE_ENABLED='true'; $env:TIKTOK_COMMENT_SESSION_MINUTES='0'
$env:TIKTOK_COMMENT_MAX_HEAP_MB='300'
$env:DOUYIN_SCHEDULER_DEVICE_ID=$Device; $env:DOUYIN_MAINTENANCE_ENABLED='false'; $env:DOUYIN_EMULATOR_ENABLED='false'
$env:DOUYIN_SCHEDULER_ENABLED=if($TaskId -gt 0){'false'}else{'true'}
& $AdbPath connect $Device
if($LASTEXITCODE -ne 0 -or "$(& $AdbPath -s $Device get-state)".Trim() -ne 'device') { throw 'TikTok ADB device is offline/unauthorized.' }
$package=& $AdbPath -s $Device shell pm path com.zhiliaoapp.musically
if(!("$package".Contains('package:'))) { throw 'Selected ADB device has no TikTok package.' }
& $Ffprobe -version | Select-Object -First 1
Write-Host "TikTok server target: $Device; transport=ADB; output=$OutputRoot; comments<=2000; commenter profiles enabled"
if($CheckOnly) { return }
if(!(Test-Path -LiteralPath (Join-Path $repo $Jar))) { throw 'Build the TikTok release JAR first. See docs/tiktok-acquisition.md.' }
$arguments=@('-Duser.timezone=Asia/Shanghai','-Dfile.encoding=UTF-8','-Dsun.stdout.encoding=UTF-8','-Dsun.stderr.encoding=UTF-8','-jar',(Join-Path $repo $Jar))
if($TaskId -gt 0) { $arguments+=@("--tiktok.single-task-id=$TaskId","--tiktok.single-task-clean=$($CleanSample.IsPresent.ToString().ToLower())") }
& (Join-Path $JavaHome 'bin/java.exe') @arguments
if($LASTEXITCODE -ne 0) { throw 'TikTok backend exited unsuccessfully; check its log.' }
