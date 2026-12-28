#ifdef Pilot
#define InstallId "AvaNevis.Test"
#define InstallFolder "AvaNevisPilot"
#define ShortcutName "AvaNevis Pilot"
#else
#define InstallId "WhisperLocal.Windows"
#define InstallFolder "AvaNevis"
#define ShortcutName "AvaNevis"
#endif
#define DesktopShortcut ShortcutName

[Setup]
AppId={#InstallId}
AppName=AvaNevis
AppVersion={#ProductVersion}
VersionInfoVersion={#ProductVersion}.0
VersionInfoProductVersion={#ProductVersion}.0
AppPublisher=AvaNevis
DefaultDirName={localappdata}\Programs\{#InstallFolder}
UsePreviousAppDir=yes
UsePreviousTasks=yes
AlwaysShowDirOnReadyPage=yes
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
DiskSpaceGBLabel=برای دریافت و نصب همهٔ مدل‌ها ۸ گیگابایت فضای آزاد پیشنهاد می‌شود. نصب یک مدل فضای کمتری می‌خواهد.
DiskSpaceMBLabel=برای دریافت و نصب همهٔ مدل‌ها ۸ گیگابایت فضای آزاد پیشنهاد می‌شود. نصب یک مدل فضای کمتری می‌خواهد.
SetupAppRunningError=آوانویس باز است. در صفحهٔ برنامه روی «خروج» بزنید و سپس نصب را ادامه دهید.
UninstallAppRunningError=آوانویس باز است. در صفحهٔ برنامه روی «خروج» بزنید و سپس حذف را ادامه دهید.

[Tasks]
Name: "desktop"; Description: "ساخت آیکون روی دسکتاپ"

[Files]
Source: "{#Stage}\*"; DestDir: "{app}"; Flags: recursesubdirs createallsubdirs ignoreversion

[Icons]
Name: "{userprograms}\{#ShortcutName}"; Filename: "{app}\AvaNevis.exe"; IconFilename: "{app}\AvaNevis-Wave.ico"
Name: "{userdesktop}\{#DesktopShortcut} {#ProductVersion}"; Filename: "{app}\AvaNevis.exe"; IconFilename: "{app}\AvaNevis-Wave.ico"; Tasks: desktop; Check: CanWriteDesktopShortcut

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
  ExistingDir, ExistingVersion: String;

function InstalledLauncher(const Folder: String): String;
var
  Directory: String;
begin
  Result := '';
  if Folder = '' then Exit;
  Directory := AddBackslash(Folder);
  if not FileExists(Directory + 'runtime\pythonw.exe') then Exit;
  if FileExists(Directory + 'AvaNevis.exe') then
    Result := Directory + 'AvaNevis.exe'
  else if FileExists(Directory + 'WhisperLocal.exe') then
    Result := Directory + 'WhisperLocal.exe';
end;

procedure InitializeWizard;
var
  Folder, Launcher, Key: String;
begin
  Key := 'Software\Microsoft\Windows\CurrentVersion\Uninstall\{#InstallId}_is1';
  if not RegQueryStringValue(HKCU, Key, 'Inno Setup: App Path', Folder) then
    RegQueryStringValue(HKCU, Key, 'InstallLocation', Folder);
  Launcher := InstalledLauncher(Folder);
  if Launcher = '' then begin
    Folder := ExpandConstant('{localappdata}\Programs\{#InstallFolder}');
    Launcher := InstalledLauncher(Folder);
  end;
  if Launcher = '' then Exit;

  ExistingDir := RemoveBackslashUnlessRoot(Folder);
  if GetVersionNumbersString(Launcher, ExistingVersion) then
    if Copy(ExistingVersion, Length(ExistingVersion) - 1, 2) = '.0' then
      SetLength(ExistingVersion, Length(ExistingVersion) - 2);
  WizardForm.DirEdit.Text := ExistingDir;
  WizardForm.WelcomeLabel2.Caption :=
    'نسخهٔ نصب‌شدهٔ آوانویس پیدا شد. این نصب‌کننده همان نسخه را در پوشهٔ فعلی به‌روزرسانی می‌کند.' + #13#10#13#10 +
    'مدل‌ها، تاریخچه و تنظیمات شما حفظ می‌شوند.';
  if ExistingVersion <> '' then
    WizardForm.WelcomeLabel2.Caption := WizardForm.WelcomeLabel2.Caption + #13#10#13#10 +
      'نسخهٔ نصب‌شده ' + ExistingVersion + '    نسخهٔ جدید {#ProductVersion}';
  Log('Updating an existing installation at ' + ExistingDir);
end;

function ShouldSkipPage(PageID: Integer): Boolean;
begin
  Result := (PageID = wpSelectDir) and (ExistingDir <> '');
end;

function PrepareToInstall(var NeedsRestart: Boolean): String;
#if !FileExists(Stage + "\runtime\msvcp140.dll")
var
  ErrorCode: Integer;
#endif
begin
  Result := '';
  if (ExistingDir <> '') and (CompareText(RemoveBackslashUnlessRoot(WizardDirValue), ExistingDir) <> 0) then begin
    Result := 'برای به‌روزرسانی، آوانویس باید در پوشهٔ نصب فعلی نصب شود.';
    Exit;
  end;
#if !FileExists(Stage + "\runtime\msvcp140.dll")
  if FileExists(ExpandConstant('{sys}\msvcp140.dll')) or
     FileExists(ExpandConstant('{app}\runtime\msvcp140.dll')) then Exit;

  Result := 'ابتدا بستهٔ Microsoft Visual C++ Redistributable نسخهٔ x64 را نصب کنید و سپس نصب آوانویس را دوباره اجرا کنید.';
  if not WizardSilent then begin
    if MsgBox(Result + #13#10 + 'صفحهٔ دانلود رسمی مایکروسافت باز شود؟', mbConfirmation, MB_YESNO) = IDYES then
      ShellExec('open', 'https://learn.microsoft.com/en-us/cpp/windows/latest-supported-vc-redist/', '', '', SW_SHOWNORMAL, ewNoWait, ErrorCode);
  end;
#endif
end;

function HasNearbyModel: Boolean;
begin
  Result := FileExists(AddBackslash(ExpandConstant('{src}')) + 'Nava-CT2-Windows.zip') or
            FileExists(AddBackslash(ExpandConstant('{src}')) + 'Givia-Persian-Turbo-CT2-Windows.zip') or
            FileExists(AddBackslash(ExpandConstant('{src}')) + 'Givia-Persian-Turbo-v5-CT2-Windows.zip') or
            FileExists(AddBackslash(ExpandConstant('{src}')) + 'Lombalo-Persian-Windows.zip') or
            FileExists(AddBackslash(ExpandConstant('{src}')) + 'Shenava-Koochik-v1.0-ONNX-Windows.zip') or
            FileExists(AddBackslash(ExpandConstant('{src}')) + 'Shenava-Rizeh-v1.6-TinyASR.zip') or
            FileExists(AddBackslash(ExpandConstant('{src}')) + 'AvaNevis-Diarization-Windows.zip') or
            FileExists(AddBackslash(ExpandConstant('{src}')) + 'TinyASR-fa-Windows.zip') or
            FileExists(AddBackslash(ExpandConstant('{src}')) + 'TinyASR-Ar-Windows.zip') or
            FileExists(AddBackslash(ExpandConstant('{src}')) + 'TinyASR-en-fa-Windows.zip');
end;

function ShortcutTargets(const Link, Target: String): Boolean;
var
  Shell, Folder, Item, Shortcut: Variant;
  ShortcutTarget: String;
begin
  Result := False;
  if not FileExists(Link) then Exit;
  try
    { WScript.Shell can replace Persian characters in TargetPath with '?'.
      Read the Unicode path through Explorer and leave unknown links alone. }
    Shell := CreateOleObject('Shell.Application');
    Folder := Shell.NameSpace(ExtractFileDir(Link));
    Item := Folder.ParseName(ExtractFileName(Link));
    Shortcut := Item.GetLink;
    ShortcutTarget := Shortcut.Path;
    Result := (ShortcutTarget <> '') and (CompareText(ExpandFileName(ShortcutTarget), ExpandFileName(Target)) = 0);
  except
    Log('Could not inspect shortcut: ' + Link);
  end;
end;

procedure RemoveOldShortcut(const Link, Target: String);
begin
  if ShortcutTargets(Link, Target) then
    if not DeleteFile(Link) then Log('Could not remove shortcut: ' + Link);
end;

function CanWriteDesktopShortcut: Boolean;
var
  Link: String;
begin
  Link := ExpandConstant('{userdesktop}\{#DesktopShortcut} {#ProductVersion}.lnk');
  Result := not FileExists(Link) or ShortcutTargets(Link, ExpandConstant('{app}\AvaNevis.exe'));
end;

function IsVersionedShortcut(const Name, Prefix: String): Boolean;
var
  I: Integer;
  Version: String;
begin
  Result := False;
  if CompareText(Copy(Name, 1, Length(Prefix) + 1), Prefix + ' ') <> 0 then Exit;
  Version := Copy(Name, Length(Prefix) + 2, Length(Name));
  if (Length(Version) < 3) or (Pos('.', Version) = 0) then Exit;
  if (Version[1] = '.') or (Version[Length(Version)] = '.') or (Pos('..', Version) <> 0) then Exit;
  for I := 1 to Length(Version) do
    if (Version[I] <> '.') and ((Version[I] < '0') or (Version[I] > '9')) then Exit;
  Result := True;
end;

function IsAvaNevisDesktopShortcut(const Name: String): Boolean;
begin
  Result := (CompareText(Name, 'AvaNevis') = 0) or (CompareText(Name, 'AvaNevis Pilot') = 0) or
    (Name = 'آوانویس') or (Name = 'ویسپر محلی') or
    IsVersionedShortcut(Name, 'AvaNevis') or IsVersionedShortcut(Name, 'AvaNevis Pilot') or
    IsVersionedShortcut(Name, 'آوانویس');
end;

procedure RefreshDesktopShortcuts(const Folder, Target, OldLauncher, KeepName: String);
var
  Search: TFindRec;
  Link, Name: String;
begin
  if not FindFirst(AddBackslash(Folder) + '*.lnk', Search) then Exit;
  try
    repeat
      Name := ChangeFileExt(Search.Name, '');
      if (CompareText(Search.Name, KeepName) <> 0) and IsAvaNevisDesktopShortcut(Name) then begin
        Link := AddBackslash(Folder) + Search.Name;
        if ShortcutTargets(Link, Target) or ShortcutTargets(Link, OldLauncher) then
          if not DeleteFile(Link) then Log('Could not remove shortcut: ' + Link);
      end;
    until not FindNext(Search);
  finally
    FindClose(Search);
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
  OldLauncher, Target, KeepName: String;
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
    DeleteFile(ExpandConstant('{app}\libraries\sherpa_onnx-2.0.3.dist-info\direct_url.json'));
    DeleteFile(ExpandConstant('{app}\libraries\sherpa_onnx_core-2.0.3.dist-info\direct_url.json'));
  end;
  Target := ExpandConstant('{app}\AvaNevis.exe');
  OldLauncher := ExpandConstant('{app}\WhisperLocal.exe');
  KeepName := '';
  if WizardIsTaskSelected('desktop') then
    KeepName := '{#DesktopShortcut} {#ProductVersion}.lnk';
  if (KeepName = '') or ShortcutTargets(ExpandConstant('{userdesktop}\') + KeepName, Target) then begin
    RefreshDesktopShortcuts(ExpandConstant('{userdesktop}'), Target, OldLauncher, KeepName);
    RefreshDesktopShortcuts(ExpandConstant('{commondesktop}'), Target, OldLauncher, KeepName);
  end;
#ifdef Pilot
  RemoveOldShortcut(ExpandConstant('{userprograms}\AvaNevis Pilot 1.6.0.lnk'), Target);
  RemoveOldShortcut(ExpandConstant('{userprograms}\آوانویس.lnk'), Target);
#endif
  if not FileExists(OldLauncher) then Exit;
  RemoveOldShortcut(ExpandConstant('{userprograms}\ویسپر محلی.lnk'), OldLauncher);
  DeleteFile(OldLauncher);
end;
