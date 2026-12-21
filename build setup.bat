@echo off
setlocal
cd /d "%~dp0"

echo [1/3] Building DropLane (Rust release)...
cargo build --release
if errorlevel 1 (
    echo ERROR: Cargo build failed.
    pause
    exit /b 1
)

echo [2/3] Copying DropLane.exe and Portable build...
copy /Y "target\release\droplane.exe" "DropLane.exe" >nul
copy /Y "target\release\droplane.exe" "DropLane-Portable.exe" >nul

echo [3/3] Compiling Inno Setup installer (DropLane-Setup.exe)...
set "ISCC=C:\Program Files (x86)\Inno Setup 6\ISCC.exe"
if not exist "%ISCC%" set "ISCC=C:\Program Files\Inno Setup 6\ISCC.exe"
if not exist "%ISCC%" set "ISCC=%LOCALAPPDATA%\Programs\Inno Setup 6\ISCC.exe"

if exist "%ISCC%" (
    "%ISCC%" "DropLane.iss"
    if errorlevel 1 (
        echo ERROR: Inno Setup compilation failed.
        pause
        exit /b 1
    )
    echo.
    echo DONE! Created:
    echo   - DropLane-Setup.exe   (One-file installer)
    echo   - DropLane-Portable.exe (Portable standalone exe)
) else (
    echo WARNING: Inno Setup 6 not found. DropLane.exe and DropLane-Portable.exe are ready.
    echo Open DropLane.iss in Inno Setup Compiler to create DropLane-Setup.exe.
)
pause
