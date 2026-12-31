@echo off
cd /d "%~dp0"
if "%JAVA_HOME%"=="" if exist "%~dp0..\..\_android_toolchain\jdk17" set "JAVA_HOME=%~dp0..\..\_android_toolchain\jdk17"
if "%ANDROID_HOME%"=="" if exist "%~dp0..\..\_android_toolchain\android-sdk" set "ANDROID_HOME=%~dp0..\..\_android_toolchain\android-sdk"
set "ANDROID_SDK_ROOT=%ANDROID_HOME%"
set "GRADLE_BIN=gradle"
if exist "%~dp0..\..\_android_toolchain\gradle-8.7\bin\gradle.bat" set "GRADLE_BIN=%~dp0..\..\_android_toolchain\gradle-8.7\bin\gradle.bat"
if not "%JAVA_HOME%"=="" set "PATH=%JAVA_HOME%\bin;%PATH%"

echo [1/2] Running unit tests and building R8-shrunk Android APK...
call "%GRADLE_BIN%" testDebugUnitTest assembleRelease
if errorlevel 1 (
    echo [ERROR] Build failed.
    pause
    exit /b 1
)

copy /Y "app\build\outputs\apk\release\app-release.apk" "audiobook-release.apk" >nul
echo [2/2] Done! Slimmed APK ready: %~dp0audiobook-release.apk
pause