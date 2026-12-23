; DropLane Inno Setup 6 Installer Script
#define MyAppName "DropLane"
#define MyAppVersion "4.9.0"
#define MyAppPublisher "Moshclusive"
#define MyAppExeName "DropLane.exe"

[Setup]
AppId={{7A9B2C11-4E3D-48F1-A1B2-998877665544}
AppName={#MyAppName}
AppVersion={#MyAppVersion}
AppVerName={#MyAppName} {#MyAppVersion}
AppPublisher={#MyAppPublisher}
DefaultDirName={localappdata}\Programs\{#MyAppName}
DefaultGroupName={#MyAppName}
DisableProgramGroupPage=yes
PrivilegesRequired=lowest
OutputDir=.
OutputBaseFilename=DropLane-Setup
SetupIconFile=assets\logo.ico
UninstallDisplayIcon={app}\{#MyAppExeName}
UninstallDisplayName={#MyAppName}
Compression=lzma2/ultra64
SolidCompression=yes
WizardStyle=modern
CloseApplications=yes
ArchitecturesInstallIn64BitMode=x64compatible

[Languages]
Name: "english"; MessagesFile: "compiler:Default.isl"

[Tasks]
Name: "sendto"; Description: "Add DropLane to Right-Click -> Send to menu"; GroupDescription: "Windows Integration:"
Name: "autostart"; Description: "Start DropLane silently in background on login (auto-receive files)"; GroupDescription: "Windows Integration:"
Name: "desktopicon"; Description: "{cm:CreateDesktopIcon}"; GroupDescription: "{cm:AdditionalIcons}"

[Files]
Source: "DropLane.exe"; DestDir: "{app}"; Flags: ignoreversion
Source: "assets\logo.ico"; DestDir: "{app}"; Flags: ignoreversion

[Icons]
Name: "{group}\{#MyAppName}"; Filename: "{app}\{#MyAppExeName}"; IconFilename: "{app}\logo.ico"
Name: "{group}\{cm:UninstallProgram,{#MyAppName}}"; Filename: "{uninstallexe}"
Name: "{autodesktop}\{#MyAppName}"; Filename: "{app}\{#MyAppExeName}"; IconFilename: "{app}\logo.ico"; Tasks: desktopicon
Name: "{userappdata}\Microsoft\Windows\SendTo\{#MyAppName}"; Filename: "{app}\{#MyAppExeName}"; IconFilename: "{app}\logo.ico"; Tasks: sendto
Name: "{userstartup}\{#MyAppName}"; Filename: "{app}\{#MyAppExeName}"; Parameters: "--tray"; IconFilename: "{app}\logo.ico"; Tasks: autostart

[UninstallDelete]
Type: files; Name: "{userappdata}\Microsoft\Windows\SendTo\{#MyAppName}.lnk"
Type: files; Name: "{userstartup}\{#MyAppName}.lnk"
Type: filesandordirs; Name: "{localappdata}\DropLane"
Type: filesandordirs; Name: "{app}"

[Run]
Filename: "{app}\{#MyAppExeName}"; Description: "{cm:LaunchProgram,{#StringChange(MyAppName, '&', '&&')}}"; Flags: nowait postinstall skipifsilent

[Code]
procedure StopDropLaneGracefully;
var
  ErrCode: Integer;
begin
  Exec('powershell.exe', '-NoProfile -WindowStyle Hidden -Command "try { Invoke-RestMethod -Method Post -Uri http://127.0.0.1:4747/api/app/quit -TimeoutSec 2 | Out-Null; Start-Sleep -Milliseconds 300 } catch {}"', '', SW_HIDE, ewWaitUntilTerminated, ErrCode);
  Exec('taskkill.exe', '/F /IM DropLane.exe /T', '', SW_HIDE, ewWaitUntilTerminated, ErrCode);
  Exec('taskkill.exe', '/F /IM SwiftShare.exe /T', '', SW_HIDE, ewWaitUntilTerminated, ErrCode);
  Sleep(250);
end;

function PrepareToInstall(var NeedsRestart: Boolean): String;
begin
  StopDropLaneGracefully;
  Result := '';
end;

function InitializeUninstall: Boolean;
begin
  StopDropLaneGracefully;
  Result := True;
end;
