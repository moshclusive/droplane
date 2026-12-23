@echo off
setlocal
cd /d "%~dp0"
set "ROOT=%~dp0android"
set "BUILD=%ROOT%\build"
set "KS=%ROOT%\droplane-release-auto.jks"
set "ALIAS=droplane"
set "PASS=%DROPLANE_KEYSTORE_PASS%"
REM 1. Auto-detect Android SDK
set "SDK=%ANDROID_HOME%"
if not defined SDK set "SDK=%ANDROID_SDK_ROOT%"
if not defined SDK set "SDK=%LOCALAPPDATA%\Android\Sdk"
if not exist "%SDK%" (
echo ERROR: Android SDK not found at "%SDK%".
goto :fail
)
REM 2. Auto-detect build-tools and platform
set "BT="
if exist "%SDK%\build-tools\35.0.0\aapt2.exe" set "BT=%SDK%\build-tools\35.0.0"
if not defined BT (
for /f "delims=" %%D in ('dir /b /ad /o-n "%SDK%\build-tools" 2^>nul') do (
if not defined BT if exist "%SDK%\build-tools\%%D\aapt2.exe" set "BT=%SDK%\build-tools\%%D"
)
)
if not defined BT (
echo ERROR: No valid Android build-tools found in "%SDK%\build-tools".
goto :fail
)
set "PLAT="
if exist "%SDK%\platforms\android-35\android.jar" set "PLAT=%SDK%\platforms\android-35\android.jar"
if not defined PLAT (
for /f "delims=" %%P in ('dir /b /ad /o-n "%SDK%\platforms" 2^>nul') do (
if not defined PLAT if exist "%SDK%\platforms\%%P\android.jar" set "PLAT=%SDK%\platforms\%%P\android.jar"
)
)
if not defined PLAT (
echo ERROR: No android.jar found in "%SDK%\platforms".
goto :fail
)
REM 3. Auto-detect JDK (javac and jar)
where javac >nul 2>&1
if errorlevel 1 (
if exist "%JAVA_HOME%\bin\javac.exe" set "PATH=%JAVA_HOME%\bin;%PATH%"
)
where javac >nul 2>&1
if errorlevel 1 (
if exist "C:\Program Files\Android\Android Studio\jbr\bin\javac.exe" set "PATH=C:\Program Files\Android\Android Studio\jbr\bin;%PATH%"
)
where javac >nul 2>&1
if errorlevel 1 (
for /d %%J in ("C:\Program Files\Java\jdk*" "C:\Program Files\Eclipse Adoptium\jdk*" "C:\Program Files\Microsoft\jdk*") do (
if exist "%%J\bin\javac.exe" set "PATH=%%J\bin;%PATH%"
)
)
where javac >nul 2>&1
if errorlevel 1 (
echo ERROR: javac.exe not found. Install JDK 17+ or Android Studio and add its bin folder to PATH.
goto :fail
)
if not exist "%KS%" (
echo ERROR: Keystore not found at "%KS%".
goto :fail
)
echo Using SDK: %SDK%
echo Using Build-Tools: %BT%
echo Using Platform: %PLAT%
echo.
if exist "%BUILD%\gen" rmdir /s /q "%BUILD%\gen"
if exist "%BUILD%\obj" rmdir /s /q "%BUILD%\obj"
if exist "%BUILD%\dex" rmdir /s /q "%BUILD%\dex"
if exist "%BUILD%\sources.txt" del /q "%BUILD%\sources.txt"
if exist "%BUILD%\classes.jar" del /q "%BUILD%\classes.jar"
mkdir "%BUILD%\gen" "%BUILD%\obj" "%BUILD%\dex"
echo [1/4] Compiling Android resources...
"%BT%\aapt2.exe" compile --dir "%ROOT%\res" -o "%BUILD%\res.zip"
if errorlevel 1 goto :fail
echo [2/4] Linking APK...
"%BT%\aapt2.exe" link -o "%BUILD%\unsigned.apk" -I "%PLAT%" --manifest "%ROOT%\AndroidManifest.xml" --java "%BUILD%\gen" "%BUILD%\res.zip" --auto-add-overlay
if errorlevel 1 goto :fail
echo [3/4] Compiling Java sources...
powershell -NoProfile -Command "$src = Get-ChildItem '%ROOT%\src','%BUILD%\gen' -Recurse -Filter '*.java' | ForEach-Object { '\"' + ($_.FullName -replace '\\','/') + '\"' }; [System.IO.File]::WriteAllLines('%BUILD%\sources.txt', $src)"
if errorlevel 1 goto :fail
javac -encoding UTF-8 -source 11 -target 11 -cp "%PLAT%" -d "%BUILD%\obj" @"%BUILD%\sources.txt"
if errorlevel 1 goto :fail
echo [4/4] Dexing, aligning and signing DropLane.apk...
jar cf "%BUILD%\classes.jar" -C "%BUILD%\obj" .
if errorlevel 1 goto :fail
call "%BT%\d8.bat" --lib "%PLAT%" --min-api 24 --output "%BUILD%\dex" "%BUILD%\classes.jar"
if errorlevel 1 goto :fail
copy /Y "%BUILD%\unsigned.apk" "%BUILD%\unsigned_dex.apk" >nul
pushd "%BUILD%\dex"
jar uf "%BUILD%\unsigned_dex.apk" classes.dex
if errorlevel 1 (
popd
goto :fail
)
popd
"%BT%\zipalign.exe" -f -p 4 "%BUILD%\unsigned_dex.apk" "%BUILD%\aligned.apk"
if errorlevel 1 goto :fail
call "%BT%\apksigner.bat" sign --ks "%KS%" --ks-key-alias "%ALIAS%" --ks-pass "pass:%PASS%" --key-pass "pass:%PASS%" --out "%~dp0DropLane.apk" "%BUILD%\aligned.apk"
if errorlevel 1 goto :fail
call "%BT%\apksigner.bat" verify "%~dp0DropLane.apk"
if errorlevel 1 goto :fail
echo.
echo DONE! Signed DropLane.apk is ready at: "%~dp0DropLane.apk"
pause
exit /b 0
:fail
echo.
echo BUILD FAILED! Check the error message above.
pause
exit /b 1