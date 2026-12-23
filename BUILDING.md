# Building DropLane

DropLane has two parts: the Windows PC app (Rust) and the Android app (Java). Build each part separately.

## PC app (Windows)

You need:

- Windows 10 or 11
- Rust (stable) from https://rustup.rs
- Microsoft C++ Build Tools
- WebView2 Runtime (already present on most Windows 11 PCs)

Then:

```powershell
cargo build --release
```

The executable is created at `target\release\droplane.exe`.

## Android app

You need:

- Android SDK with build-tools 35.0.0 and platform android-35
- JDK 11 or newer
- Your own signing keystore

Set your keystore password in an environment variable, never in a file:

```powershell
$env:DROPLANE_KEYSTORE_PASS = "your-keystore-password"
```

Place your own keystore at `android\droplane-release-auto.jks`, then build with the Android SDK command line tools: compile resources with `aapt2`, compile the Java sources in `android\src` with `javac`, convert to dex with `d8`, package and align the APK, and sign it with `apksigner` using your keystore and the `DROPLANE_KEYSTORE_PASS` environment variable.

**Never commit a keystore, a keystore password, or your personal `droplane.json` config.** The `.gitignore` already covers them.

## Installer

The Windows installer script is `DropLane.iss` (Inno Setup). Build the PC app first, copy `target\release\droplane.exe` to `DropLane.exe` in the project root, then compile the script with Inno Setup (`ISCC.exe DropLane.iss`).
