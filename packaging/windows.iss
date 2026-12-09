[Setup]
#ifdef Pilot
AppId=AvaNevis.Test
#else
AppId=WhisperLocal.Windows
#endif
AppName=AvaNevis
AppVersion={#ProductVersion}
AppPublisher=AvaNevis
#ifdef Pilot
DefaultDirName={localappdata}\Programs\AvaNevisPilot
UsePreviousAppDir=no
UsePreviousTasks=no
#else
DefaultDirName={localappdata}\Programs\AvaNevis
#endif
DisableProgramGroupPage=yes
DisableDirPage=no
DisableWelcomePage=no
PrivilegesRequired=lowest
ArchitecturesAllowed=x64os
ArchitecturesInstallIn64BitMode=x64os
MinVersion=10.0
#ifdef Pilot
AppMutex=Local\WhisperLocalPilotRunning
#else
AppMutex=Local\WhisperLocalProductRunning
#endif
CloseApplications=no
RestartApplications=no
UninstallDisplayIcon={app}\AvaNevis-Wave.ico
OutputDir={#Destination}
#ifdef Pilot
OutputBaseFilename=AvaNevis-{#ProductVersion}-Windows-x64-Pilot-Setup
#else
OutputBaseFilename=AvaNevis-{#ProductVersion}-Windows-x64-Setup
#endif
Compression=lzma2/fast
SolidCompression=yes
WizardStyle=modern
SetupIconFile={#Stage}\AvaNevis-Wave.ico

[Languages]
Name: "farsi"; MessagesFile: "{#FarsiMessages}"

[Messages]
WelcomeLabel2=آوانویس روی حساب کاربری شما نصب می‌شود.%n%nپس از نصب، برای دانلود مدل پیشنهادی گویا یا انتخاب یک بستهٔ آفلاین، برنامه را باز کنید.
SelectDirDesc=محل ذخیرهٔ برنامه و مدل‌ها را انتخاب کنید.
SelectDirLabel3=مدل‌ها در زیرپوشهٔ models همین مسیر ذخیره می‌شوند.
SelectDirBrowseLabel=برای انتخاب پوشهٔ دیگر روی «تغییر…» بزنید.
ButtonWizardBrowse=تغییر...
ButtonBrowse=تغییر...
DiskSpaceGBLabel=برای برنامه و همهٔ مدل‌ها، ۶ گیگابایت فضای آزاد در نظر بگیرید.
DiskSpaceMBLabel=برای برنامه و همهٔ مدل‌ها، ۶ گیگابایت فضای آزاد در نظر بگیرید.
SetupAppRunningError=آوانویس باز است. در صفحهٔ برنامه روی «خروج» بزنید و سپس نصب را ادامه دهید.
UninstallAppRunningError=آوانویس باز است. در صفحهٔ برنامه روی «خروج» بزنید و سپس حذف را ادامه دهید.

[Tasks]
Name: "desktop"; Description: "ساخت آیکون روی دسکتاپ"

[Files]
Source: "{#Stage}\*"; DestDir: "{app}"; Flags: recursesubdirs createallsubdirs ignoreversion

[Icons]
#ifdef Pilot
Name: "{userprograms}\آوانویس"; Filename: "{app}\AvaNevis.exe"; IconFilename: "{app}\AvaNevis-Wave.ico"
Name: "{userdesktop}\آوانویس"; Filename: "{app}\AvaNevis.exe"; IconFilename: "{app}\AvaNevis-Wave.ico"; Tasks: desktop
#else
Name: "{userprograms}\AvaNevis"; Filename: "{app}\AvaNevis.exe"; IconFilename: "{app}\AvaNevis-Wave.ico"
Name: "{userdesktop}\AvaNevis"; Filename: "{app}\AvaNevis.exe"; IconFilename: "{app}\AvaNevis-Wave.ico"; Tasks: desktop
#endif

#ifndef Pilot
[Registry]
Root: HKCU; Subkey: "Software\WhisperLocal"; ValueType: string; ValueName: "OfflineFolder"; ValueData: "{src}"; Flags: uninsdeletekeyifempty uninsdeletevalue; Check: HasNearbyModel
#endif

[Run]
Filename: "{app}\AvaNevis.exe"; Description: "باز کردن آوانویس"; Flags: postinstall nowait skipifsilent

[UninstallDelete]
Type: files; Name: "{app}\upgraded-version.txt"

[Code]
var
  RefreshingInstalledProgram: Boolean;
  HasPreviousVersion: Boolean;
  PreviousVersion: Int64;

#if !FileExists(Stage + "\runtime\msvcp140.dll")
function PrepareToInstall(var NeedsRestart: Boolean): String;
var
  ErrorCode: Integer;
begin
  Result := '';
  if FileExists(ExpandConstant('{sys}\msvcp140.dll')) or
     FileExists(ExpandConstant('{app}\runtime\msvcp140.dll')) then Exit;

  Result := 'ابتدا بستهٔ Microsoft Visual C++ Redistributable نسخهٔ x64 را نصب کنید و سپس نصب آوانویس را دوباره اجرا کنید.';
  if not WizardSilent then begin
    if MsgBox(Result + #13#10 + 'صفحهٔ دانلود رسمی مایکروسافت باز شود؟', mbConfirmation, MB_YESNO) = IDYES then
      ShellExec('open', 'https://learn.microsoft.com/en-us/cpp/windows/latest-supported-vc-redist/', '', '', SW_SHOWNORMAL, ewNoWait, ErrorCode);
  end;
end;
#endif

function HasNearbyModel: Boolean;
begin
  Result := FileExists(AddBackslash(ExpandConstant('{src}')) + 'Nava-CT2-Windows.zip') or
            FileExists(AddBackslash(ExpandConstant('{src}')) + 'Givia-Persian-Turbo-CT2-Windows.zip') or
            FileExists(AddBackslash(ExpandConstant('{src}')) + 'Givia-Persian-Turbo-v5-CT2-Windows.zip') or
            FileExists(AddBackslash(ExpandConstant('{src}')) + 'Lombalo-Persian-Windows.zip') or
            FileExists(AddBackslash(ExpandConstant('{src}')) + 'Shenava-Koochik-v1.0-ONNX-Windows.zip') or
            FileExists(AddBackslash(ExpandConstant('{src}')) + 'TinyASR-en-fa-Windows.zip');
end;

procedure RemoveOldShortcut(const Link, Target: String);
var
  Shell, Shortcut: Variant;
begin
  if not FileExists(Link) then Exit;
  try
    Shell := CreateOleObject('WScript.Shell');
    Shortcut := Shell.CreateShortcut(Link);
    if CompareText(Shortcut.TargetPath, Target) = 0 then
      DeleteFile(Link);
  except
    Log('Could not refresh the legacy shortcut.');
  end;
end;

procedure RemoveReplacedSource(const ModuleName: String);
var
  Source: String;
begin
  Source := AddBackslash(ExpandConstant('{app}')) + ModuleName + '.py';
  if FileExists(Source) and FileExists(Source + 'c') then
    if not DeleteFile(Source) then
      Log('Could not remove replaced module: ' + Source);
end;

procedure CurStepChanged(CurStep: TSetupStep);
var
  OldLauncher: String;
  InstalledVersion: Int64;
begin
  if CurStep = ssInstall then begin
    RefreshingInstalledProgram := FileExists(ExpandConstant('{app}\AvaNevis.exe')) and
      FileExists(ExpandConstant('{app}\runtime\pythonw.exe'));
    if FileExists(ExpandConstant('{app}\runtime\pythonw.exe')) then begin
      HasPreviousVersion := GetPackedVersion(ExpandConstant('{app}\AvaNevis.exe'), PreviousVersion);
      if not HasPreviousVersion then
        HasPreviousVersion := GetPackedVersion(ExpandConstant('{app}\WhisperLocal.exe'), PreviousVersion);
    end;
  end;
  if CurStep <> ssPostInstall then Exit;
  if HasPreviousVersion and GetPackedVersion(ExpandConstant('{app}\AvaNevis.exe'), InstalledVersion) then
    if ComparePackedVersion(InstalledVersion, PreviousVersion) > 0 then
      if not SaveStringToFile(ExpandConstant('{app}\upgraded-version.txt'), '{#ProductVersion}', False) then
        Log('Could not write the upgrade version.');
  if RefreshingInstalledProgram then begin
    RemoveReplacedSource('app');
    RemoveReplacedSource('model_setup');
    RemoveReplacedSource('runtime_support');
    RemoveReplacedSource('inference_worker');
    RemoveReplacedSource('tinyasr_engine');
    RemoveReplacedSource('windows_update');
    RemoveReplacedSource('product_start');
    DeleteFile(ExpandConstant('{app}\libraries\ctranslate2\cudnn64_9.dll'));
  end;
#ifdef Pilot
  RemoveOldShortcut(ExpandConstant('{userprograms}\AvaNevis Pilot 1.6.0.lnk'), ExpandConstant('{app}\AvaNevis.exe'));
  RemoveOldShortcut(ExpandConstant('{userdesktop}\AvaNevis Pilot 1.6.0.lnk'), ExpandConstant('{app}\AvaNevis.exe'));
#else
  if WizardIsTaskSelected('desktop') then begin
    RemoveOldShortcut(ExpandConstant('{userdesktop}\AvaNevis 1.5.0.lnk'), ExpandConstant('{app}\AvaNevis.exe'));
    RemoveOldShortcut(ExpandConstant('{userdesktop}\AvaNevis 1.3.lnk'), ExpandConstant('{app}\AvaNevis.exe'));
  end;
#endif
  OldLauncher := ExpandConstant('{app}\WhisperLocal.exe');
  if not FileExists(OldLauncher) then Exit;
  RemoveOldShortcut(ExpandConstant('{userprograms}\ویسپر محلی.lnk'), OldLauncher);
  RemoveOldShortcut(ExpandConstant('{userdesktop}\ویسپر محلی.lnk'), OldLauncher);
  DeleteFile(OldLauncher);
end;
