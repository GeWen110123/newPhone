@echo off
rem ============================================================================
rem  Start Appium 1.22.3 for LDPlayer 9 (port 4725, ADB 5037).
rem  Runs in the foreground: keep this window open; Ctrl+C or close it to stop.
rem  Must use the same ADB as the backend: D:\D3SereinLab\sdk-win platform-tools.
rem ============================================================================
setlocal

set "ANDROID_HOME=D:\D3SereinLab\sdk-win"
set "ANDROID_SDK_ROOT=D:\D3SereinLab\sdk-win"
set "JAVA_HOME=C:\Program Files\Java\jdk-21"
set "ADB_SERVER_PORT=5037"
set "ANDROID_ADB_SERVER_PORT=5037"
set "ADB_SERVER_SOCKET=tcp:127.0.0.1:5037"
set "PATH=%JAVA_HOME%\bin;%ANDROID_HOME%\platform-tools;%PATH%"

set "APPIUM_DIR=D:\D3SereinLab\tools\appium"
set "APPIUM_MAIN=node_modules\appium\build\lib\main.js"
set "NODE_EXE=C:\Program Files\nodejs\node.exe"

if not exist "%NODE_EXE%" (
  echo [ERROR] node.exe not found: %NODE_EXE%
  pause
  exit /b 1
)
if not exist "%APPIUM_DIR%\%APPIUM_MAIN%" (
  echo [ERROR] Appium not found: %APPIUM_DIR%\%APPIUM_MAIN%
  echo         Install it with: npm install appium@1.22.3 --prefix %APPIUM_DIR%
  pause
  exit /b 1
)

rem -- refuse to start if 4725 is already taken -------------------------------
netstat -ano | findstr /c:"127.0.0.1:4725" | findstr /i "LISTENING" >nul 2>&1
if not errorlevel 1 (
  echo [WARN] Port 4725 is already listening - reusing the running Appium instead.
  curl.exe -s http://127.0.0.1:4725/wd/hub/status
  echo.
  pause
  exit /b 0
)

cd /d "%APPIUM_DIR%"
echo Starting Appium 1.22.3 on http://127.0.0.1:4725/wd/hub
echo   ANDROID_HOME=%ANDROID_HOME%
echo   ADB_SERVER_PORT=%ADB_SERVER_PORT%
echo   Keep this window open. Ctrl+C to stop.
echo.
"%NODE_EXE%" "%APPIUM_MAIN%" --address 127.0.0.1 --port 4725 --log-timestamp
