@echo off
setlocal
cd /d "%~dp0"

set "SDK=%LOCALAPPDATA%\Android\Sdk"
set "BT=%SDK%\build-tools\35.0.0"
set "PLAT=%SDK%\platforms\android-35\android.jar"
set "ROOT=%~dp0android"
set "BUILD=%ROOT%\build"
set "KS=%ROOT%\droplane-release-auto.jks"
set "ALIAS=droplane"
set "PASS=%DROPLANE_KEYSTORE_PASS%"

if exist "%BUILD%\gen" rmdir /s /q "%BUILD%\gen"
if exist "%BUILD%\obj" rmdir /s /q "%BUILD%\obj"
if exist "%BUILD%\dex" rmdir /s /q "%BUILD%\dex"
mkdir "%BUILD%\gen" "%BUILD%\obj" "%BUILD%\dex"

echo [1/4] Compiling Android resources...
"%BT%\aapt2.exe" compile --dir "%ROOT%\res" -o "%BUILD%\res.zip" || exit /b 1

echo [2/4] Linking APK...
"%BT%\aapt2.exe" link -o "%BUILD%\unsigned.apk" -I "%PLAT%" --manifest "%ROOT%\AndroidManifest.xml" --java "%BUILD%\gen" "%BUILD%\res.zip" --auto-add-overlay || exit /b 1

echo [3/4] Compiling Java sources...
powershell -NoProfile -Command "$files = Get-ChildItem '%ROOT%\src','%BUILD%\gen' -Recurse -Filter '*.java' | ForEach-Object { $_.FullName }; & javac -encoding UTF-8 -source 11 -target 11 -cp '%PLAT%' -d '%BUILD%\obj' $files" || exit /b 1

echo [4/4] Dexing, aligning and signing DropLane.apk...
powershell -NoProfile -Command "$cls = Get-ChildItem '%BUILD%\obj' -Recurse -Filter '*.class' | ForEach-Object { $_.FullName }; & '%BT%\d8.bat' --lib '%PLAT%' --min-api 24 --output '%BUILD%\dex' $cls" || exit /b 1
copy /Y "%BUILD%\unsigned.apk" "%BUILD%\unsigned_dex.apk" >nul
pushd "%BUILD%\dex"
jar uf "%BUILD%\unsigned_dex.apk" classes.dex || (popd & exit /b 1)
popd
"%BT%\zipalign.exe" -f -p 4 "%BUILD%\unsigned_dex.apk" "%BUILD%\aligned.apk" || exit /b 1
call "%BT%\apksigner.bat" sign --ks "%KS%" --ks-key-alias "%ALIAS%" --ks-pass "pass:%PASS%" --key-pass "pass:%PASS%" --out "%~dp0DropLane.apk" "%BUILD%\aligned.apk" || exit /b 1
call "%BT%\apksigner.bat" verify "%~dp0DropLane.apk" || exit /b 1

echo DONE! Signed DropLane.apk is ready.
