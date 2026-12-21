@echo off
cd /d "%~dp0"
if exist "DropLane.exe" (
    start "" "DropLane.exe"
) else if exist "target\release\droplane.exe" (
    start "" "target\release\droplane.exe"
) else (
    echo DropLane.exe not found. Building release...
    cargo build --release
    if errorlevel 1 (
        echo Build failed!
        pause
        exit /b 1
    )
    copy /Y "target\release\droplane.exe" "DropLane.exe" >nul
    start "" "DropLane.exe"
)
