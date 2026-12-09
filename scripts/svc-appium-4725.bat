@echo off
rem ============================================================================
rem  Appium 1.22.3 后台启动脚本（供 Windows 计划任务调用，不弹窗、不 pause）。
rem  ADB 与后端必须使用同一套：D:\D3SereinLab\sdk-win\platform-tools，端口 5037。
rem  停止：schtasks /End /TN PhoneAppium4725  或结束监听 4725 的 node 进程。
rem ============================================================================
setlocal
set "ANDROID_HOME=D:\D3SereinLab\sdk-win"
set "ANDROID_SDK_ROOT=D:\D3SereinLab\sdk-win"
set "JAVA_HOME=C:\Program Files\Java\jdk-21"
set "ADB_SERVER_PORT=5037"
set "ANDROID_ADB_SERVER_PORT=5037"
set "ADB_SERVER_SOCKET=tcp:127.0.0.1:5037"
set "APPIUM_HOME=D:\D3SereinLab\tools\appium"
set "PATH=%JAVA_HOME%\bin;%ANDROID_HOME%\platform-tools;%PATH%"
set "NODE_EXE=C:\Program Files\nodejs\node.exe"
set "LAB=E:\IdeaProjects\phone\newPhone"

cd /d "%LAB%"
if not exist "logs" mkdir "logs"
"%NODE_EXE%" "scripts\appium-keepalive.js" --address 127.0.0.1 --port 4725 --log-timestamp 1>>"logs\appium-4725.out.log" 2>>"logs\appium-4725.err.log"
