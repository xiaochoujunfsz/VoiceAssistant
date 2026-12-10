@echo off
chcp 65001 >nul
setlocal

set "JAVA_HOME=E:\codexfiles\android-studio-update-20261123\backup\jbr-17"
set "ANDROID_HOME=E:\androidstudio\sdk"
set "GRADLE_BAT=C:\Users\Administrator\.gradle\wrapper\dists\gradle-8.9-bin\49kpq25tlgu1k8rvw6kjj2qu9\gradle-8.9\bin\gradle.bat"

echo [1/2] 正在本地编译安卓展厅大屏离线版 APK...
cd /d "%~dp0android"
call "%GRADLE_BAT%" assembleDebug --no-daemon
if errorlevel 1 (
    echo 编译失败，请检查上方错误信息。
    pause
    exit /b 1
)

echo [2/2] 正在复制 APK 到 release 目录...
if not exist "%~dp0release" mkdir "%~dp0release"
copy /Y "%~dp0android\app\build\outputs\apk\debug\app-debug.apk" "%~dp0release\离线语音视频控制助手_安卓大屏离线版.apk" >nul

echo.
echo 编译完成！输出文件：
echo %~dp0release\离线语音视频控制助手_安卓大屏离线版.apk
pause
