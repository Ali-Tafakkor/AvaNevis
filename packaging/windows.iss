[Setup]
#ifdef Pilot
AppId=AvaNevis.Test
#else
AppId=WhisperLocal.Windows
#endif
AppName=AvaNevis
AppVersion={#ProductVersion}
AppPublisher=AvaNevis
DefaultDirName={localappdata}\Programs\AvaNevis
DisableProgramGroupPage=yes
DisableDirPage=no
DisableWelcomePage=no
PrivilegesRequired=lowest
ArchitecturesAllowed=x64os
ArchitecturesInstallIn64BitMode=x64os
MinVersion=10.0
#ifndef Pilot
AppMutex=Local\WhisperLocalProductRunning
#endif
UninstallDisplayIcon={app}\AvaNevis-Wave.ico
OutputDir={#Destination}
OutputBaseFilename=AvaNevis-{#ProductVersion}-Windows-x64-Setup
Compression=lzma2/fast
SolidCompression=yes
WizardStyle=modern
SetupIconFile={#Stage}\AvaNevis-Wave.ico

[Languages]
Name: "farsi"; MessagesFile: "{#FarsiMessages}"

[Messages]
WelcomeLabel2=آوانویس روی حساب کاربری شما نصب می‌شود.%n%nپس از نصب، برای دانلود مدل نوا یا انتخاب یک بستهٔ آفلاین، برنامه را باز کنید.
SelectDirDesc=محل ذخیرهٔ برنامه و مدل‌ها را انتخاب کنید.
SelectDirLabel3=مدل‌ها در زیرپوشهٔ models همین مسیر ذخیره می‌شوند.
SelectDirBrowseLabel=برای انتخاب پوشهٔ دیگر روی «تغییر…» بزنید.
ButtonWizardBrowse=تغییر...
ButtonBrowse=تغییر...
DiskSpaceGBLabel=برای مدل‌ها حداکثر حدود ۲٫۵ گیگابایت فضا مورد نیاز است.%nبرای برنامه و هر دو مدل، ۳ گیگابایت فضای آزاد در نظر بگیرید.
DiskSpaceMBLabel=برای مدل‌ها حداکثر حدود ۲٫۵ گیگابایت فضا مورد نیاز است.%nبرای برنامه و هر دو مدل، ۳ گیگابایت فضای آزاد در نظر بگیرید.
SetupAppRunningError=آوانویس باز است. در صفحهٔ برنامه روی «خروج» بزنید و سپس نصب را ادامه دهید.
UninstallAppRunningError=آوانویس باز است. در صفحهٔ برنامه روی «خروج» بزنید و سپس حذف را ادامه دهید.

[Tasks]
Name: "desktop"; Description: "ساخت آیکون روی دسکتاپ"

[Files]
Source: "{#Stage}\*"; DestDir: "{app}"; Flags: recursesubdirs createallsubdirs ignoreversion

#ifndef Pilot
[Icons]
Name: "{userprograms}\AvaNevis"; Filename: "{app}\AvaNevis.exe"; IconFilename: "{app}\AvaNevis-Wave.ico"
Name: "{userdesktop}\AvaNevis {#ProductVersion}"; Filename: "{app}\AvaNevis.exe"; IconFilename: "{app}\AvaNevis-Wave.ico"; Tasks: desktop
#endif

#ifndef Pilot
[Registry]
Root: HKCU; Subkey: "Software\WhisperLocal"; ValueType: string; ValueName: "OfflineFolder"; ValueData: "{src}"; Flags: uninsdeletekeyifempty uninsdeletevalue; Check: HasNearbyModel
#endif

[Run]
Filename: "{app}\AvaNevis.exe"; Description: "باز کردن آوانویس"; Flags: postinstall nowait skipifsilent

[Code]
var
  RefreshingInstalledProgram: Boolean;

function HasNearbyModel: Boolean;
begin
  Result := FileExists(AddBackslash(ExpandConstant('{src}')) + 'Nava-CT2-Windows.zip') or
            FileExists(AddBackslash(ExpandConstant('{src}')) + 'Givia-Persian-Turbo-CT2-Windows.zip');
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
begin
  if CurStep = ssInstall then
    RefreshingInstalledProgram := FileExists(ExpandConstant('{app}\AvaNevis.exe')) and
      FileExists(ExpandConstant('{app}\runtime\pythonw.exe'));
  if CurStep <> ssPostInstall then Exit;
  if RefreshingInstalledProgram then begin
    RemoveReplacedSource('app');
    RemoveReplacedSource('model_setup');
    RemoveReplacedSource('product_start');
  end;
#ifndef Pilot
  if WizardIsTaskSelected('desktop') then begin
    RemoveOldShortcut(ExpandConstant('{userdesktop}\AvaNevis.lnk'), ExpandConstant('{app}\AvaNevis.exe'));
    RemoveOldShortcut(ExpandConstant('{userdesktop}\AvaNevis 1.3.lnk'), ExpandConstant('{app}\AvaNevis.exe'));
  end;
#endif
  OldLauncher := ExpandConstant('{app}\WhisperLocal.exe');
  if not FileExists(OldLauncher) then Exit;
  RemoveOldShortcut(ExpandConstant('{userprograms}\ویسپر محلی.lnk'), OldLauncher);
  RemoveOldShortcut(ExpandConstant('{userdesktop}\ویسپر محلی.lnk'), OldLauncher);
  DeleteFile(OldLauncher);
end;
