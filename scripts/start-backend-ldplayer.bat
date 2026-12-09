@echo off
rem Launch the backend bound to the LDPlayer instance (device emulator-5554).
setlocal
set "JAVA_HOME=C:\Program Files\Java\jdk-21"
set "ADB_PATH=D:\D3SereinLab\sdk-win\platform-tools\adb.exe"
set "ADB_SERVER_PORT=5037"
set "ANDROID_ADB_SERVER_PORT=5037"
set "ADB_SERVER_SOCKET=tcp:127.0.0.1:5037"
set "APPIUM_URL=http://127.0.0.1:4725/wd/hub"
set "DOUYIN_SCHEDULER_ENABLED=true"
set "DOUYIN_SCHEDULER_DEVICE_ID=emulator-5554"
set "DOUYIN_MAINTENANCE_ENABLED=false"
cd /d "E:\IdeaProjects\phone\newPhone"
"%JAVA_HOME%\bin\java.exe" -Duser.timezone=Asia/Shanghai -jar "target\phone.jar" --server.port=8099 >> "C:\Users\123456\AppData\Local\Temp\phone-8099-ldplayer.log" 2>&1
