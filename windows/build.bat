@echo off
cd /d "%~dp0"
call npm install
call npm run dist
echo.
echo Done: see the dist\ folder
pause
