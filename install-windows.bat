@echo off
echo ===================================================
echo OBS SRT Meeting App - Manual Installer
echo ===================================================

set "PLUGIN_NAME=srt-meeting-app"
set "TARGET_DIR=%APPDATA%\obs-studio\plugins\%PLUGIN_NAME%"

echo Checking for plugin files...
if not exist "bin\64bit\%PLUGIN_NAME%.dll" (
    echo [ERROR] Could not find bin\64bit\%PLUGIN_NAME%.dll
    echo Please make sure you extracted the entire .zip file and are running
    echo this script from inside the extracted folder.
    pause
    exit /b 1
)

echo.
echo Installing to: %TARGET_DIR%
echo.

if not exist "%TARGET_DIR%" mkdir "%TARGET_DIR%"

echo Copying binaries...
xcopy /E /I /Y "bin" "%TARGET_DIR%\bin"

echo Copying data resources...
xcopy /E /I /Y "data" "%TARGET_DIR%\data"

echo.
echo ===================================================
echo [SUCCESS] Plugin installed successfully! 
echo Please restart OBS Studio to see the SRT Meeting Dock.
echo ===================================================
pause
