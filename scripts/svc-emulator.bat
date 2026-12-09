@echo off
rem Start LDPlayer instance 0 (dnplayer.exe). ADB local port = 5555 + index*2.
setlocal
set "LDHOME=C:\leidian\LDPlayer9"
if not exist "%LDHOME%\dnplayer.exe" echo [ERROR] dnplayer.exe not found >> "E:\IdeaProjects\phone\newPhone\logs\emulator.boot.log" & exit /b 1
cd /d "%LDHOME%"
echo [boot] %DATE% %TIME% starting dnplayer index=0 >> "E:\IdeaProjects\phone\newPhone\logs\emulator.boot.log"
start "" "%LDHOME%\dnplayer.exe" index=0
