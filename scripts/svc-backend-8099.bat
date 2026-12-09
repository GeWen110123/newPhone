@echo off
rem Backend phone.jar on port 8099, bound to LDPlayer instance 0 (emulator-5554).
setlocal
set "JAVA_HOME=C:\Program Files\Java\jdk-21"
set "ADB_HOME=D:\D3SereinLab\sdk-win\platform-tools"
set "ADB_SERVER_PORT=5037"
set "ANDROID_ADB_SERVER_PORT=5037"
set "ADB_SERVER_SOCKET=tcp:127.0.0.1:5037"
set "APPIUM_URL=http://127.0.0.1:4725/wd/hub"
set "DOUYIN_SCHEDULER_ENABLED=true"
set "DOUYIN_SCHEDULER_DEVICE_ID=emulator-5554"
set "DOUYIN_MAINTENANCE_ENABLED=false"
set "PATH=%JAVA_HOME%\bin;%ADB_HOME%;%PATH%"
set "LAB=E:\IdeaProjects\phone\newPhone"

cd /d "%LAB%"
if not exist "logs" mkdir "logs"
echo [boot] %DATE% %TIME% cwd=%CD% >> "logs\backend-8099.boot.log"
if not exist "target\phone.jar" echo [ERROR] target\phone.jar missing >> "logs\backend-8099.boot.log" & exit /b 1
"%JAVA_HOME%\bin\java.exe" -Duser.timezone=Asia/Shanghai -jar "target\phone.jar" --server.port=8099 1>>"logs\backend-8099.out.log" 2>>"logs\backend-8099.err.log"
