@echo off
rem ============================================================================
rem  前端 dev server（Vite，端口 5566）后台启动脚本（供 Windows 计划任务调用）。
rem  5566 是刻意避开 5555（雷电 ADB 本地端口）。
rem  停止：schtasks /End /TN PhoneVite5566  或结束监听 5566 的 node 进程。
rem ============================================================================
setlocal
set "PATH=C:\Program Files\nodejs;C:\Users\123456\.workbuddy\binaries\node\versions\22.22.2-6;%PATH%"
set "FE=E:\IdeaProjects\phone\newDyProject"

cd /d "%FE%"
if not exist "node_modules" echo [WARN] node_modules missing, run npm install first
call npm run dev 1>>"vite-dev-1208.log" 2>>"vite-dev-1208.err.log"
