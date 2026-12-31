@echo off
rem Builds the TeleDrive Android APK (release, signed with teledrive.jks).
setlocal
cd /d "%~dp0"
call gradlew.bat assembleRelease --console=plain
if errorlevel 1 exit /b 1
copy /Y "app\build\outputs\apk\release\app-release.apk" "TeleDrive-0.1.0.apk" >nul
echo.
echo APK: %~dp0TeleDrive-0.1.0.apk
pause
