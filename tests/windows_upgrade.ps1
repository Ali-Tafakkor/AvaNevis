# Run only on an ephemeral GitHub-hosted Windows machine. Both installers use HKCU.
$ErrorActionPreference = 'Stop'
if ($env:GITHUB_ACTIONS -ne 'true' -or $env:RUNNER_ENVIRONMENT -ne 'github-hosted' -or
    $env:RUNNER_OS -ne 'Windows' -or !$env:RUNNER_TEMP) {
    throw 'This installer test requires an isolated, hosted Windows runner.'
}
$work = Join-Path $env:RUNNER_TEMP 'avanevis-qa'
$null = New-Item -ItemType Directory -Path $work
$framework = Join-Path $env:WINDIR 'Microsoft.NET/Framework64/v4.0.30319'
& "$framework/csc.exe" /nologo /codepage:65001 /platform:x64 /reference:System.Windows.Forms.dll /reference:System.Drawing.dll /reference:System.Web.Extensions.dll "/reference:$framework\WPF\UIAutomationClient.dll" "/reference:$framework\WPF\UIAutomationTypes.dll" "/reference:$framework\WPF\WindowsBase.dll" "/out:$work/TypingChecks.exe" tests\WindowsTypingChecks.cs packaging\DirectTyping.cs packaging\GlobalShortcut.cs
if ($LASTEXITCODE) { throw 'Unable to compile the native input checks' }
& "$work/TypingChecks.exe"
if ($LASTEXITCODE) { throw 'Native direct typing checks failed' }
$version = (Get-Content -Raw -Encoding utf8 release_notes.json | ConvertFrom-Json).version
if ($version -notmatch '^\d+\.\d+\.\d+$') { throw 'Invalid version' }
$archiveBase = 'https://github.com/Ali-Tafakkor/AvaNevis-Downloads/releases/download/v2.0.0'
$inno = Join-Path $work 'inno'
$messages = Join-Path $work 'Farsi.isl'
$output = Join-Path $PWD 'dist/windows-x64'
$null = New-Item -ItemType Directory -Path $output
$report = ([regex]::Match((Get-Content -Raw packaging/linux/build.py), 'REPORT_URL = "([^"]+)"')).Groups[1].Value
if (!$report.StartsWith('https://') -or !$report.EndsWith('/v1/reports')) { throw 'Missing reporting endpoint' }

function Confirm-FileDigest([string]$File, [string]$Digest) {
    if ((Get-FileHash -LiteralPath $File -Algorithm SHA256).Hash -ne $Digest) {
        throw "Unexpected SHA-256 for $File"
    }
}

function Receive-CheckedFile([string]$Uri, [string]$File, [string]$Digest) {
    curl.exe --retry 4 -fsSL --proto '=https' --proto-redir '=https' -o $File $Uri
    if ($LASTEXITCODE) { throw "Download failed for $File" }
    Confirm-FileDigest $File $Digest
}

function Invoke-SilentSetup([string]$File, [string]$Options) {
    $proc = Start-Process -FilePath $File -ArgumentList $Options -WindowStyle Hidden -PassThru -Wait
    if ($proc.ExitCode -ne 0) { throw "Setup failed with exit code $($proc.ExitCode)" }
}

function Invoke-UpgradePhase([string]$Phase, [string]$Folder, [string]$Profile) {
    python -B tests/desktop_upgrade.py $Phase --program $Folder --work $Profile --sample $sample
    if ($LASTEXITCODE) { throw "Upgrade failed during $Phase" }
}

function Confirm-DesktopLink([string]$Shortcut, [string]$Target) {
    $desktop = [Environment]::GetFolderPath('DesktopDirectory')
    $link = Join-Path $desktop "$Shortcut.lnk"
    if (!(Test-Path -LiteralPath $link -PathType Leaf)) { throw "Missing $Shortcut" }
    $shell = New-Object -ComObject Shell.Application
    $actual = $shell.Namespace($desktop).ParseName("$Shortcut.lnk").GetLink.Path
    if ($actual -ne $Target) { throw "Wrong desktop shortcut for $Shortcut" }
}

# Fetch the compiler and its Persian translation at the same reviewed revision.
$compiler = Join-Path $work 'inno-setup.exe'
Receive-CheckedFile 'https://github.com/jrsoftware/issrc/releases/download/is-7_1_1/innosetup-7.1.1-x64.exe' $compiler '8a5a6711c3766a6e5fb74f280ba0e3551e719ce94538d901fdbd1f8f9920b3f0'
Receive-CheckedFile 'https://raw.githubusercontent.com/jrsoftware/issrc/is-7_1_1/Files/Languages/Unofficial/Farsi.isl' $messages '9d8c569388478d71702ac9e17461f24f1842b9ac1ee6cc146ba6d14964e66520'
$quiet = '/VERYSILENT /SUPPRESSMSGBOXES /NORESTART /SP-'
Invoke-SilentSetup $compiler ($quiet + ' /CURRENTUSER /NOICONS /DIR="' + $inno + '"')

# Use only the five checked synthetic inputs from the shared workflow.
$fixtures = Join-Path $env:RUNNER_TEMP 'samples'
$sample = Join-Path $fixtures 'fa.wav'
$expected = @('ar.wav', 'ar-espeak.wav', 'en.wav', 'en-espeak.wav', 'fa.wav')
foreach ($row in Get-Content -LiteralPath (Join-Path $fixtures 'SHA256SUMS.txt')) {
    if ($row -notmatch '^([a-f0-9]{64})  ([a-z-]+[.]wav)$' -or $Matches[2] -cnotin $expected) {
        throw 'Unexpected speech input'
    }
    Confirm-FileDigest (Join-Path $fixtures $Matches[2]) $Matches[1]
    $expected = @($expected | Where-Object { $_ -cne $Matches[2] })
}
if ($expected.Count) { throw 'Missing speech inputs' }

$checksums = @()
$desktop = [Environment]::GetFolderPath('DesktopDirectory')
$other = Join-Path $desktop 'AvaNevis 0.1.0.lnk'
if (Test-Path -LiteralPath $other) { throw 'Test requires an empty desktop' }
$fixture = (New-Object -ComObject WScript.Shell).CreateShortcut($other)
$fixture.TargetPath = $compiler
$fixture.Save()
$otherHash = (Get-FileHash -LiteralPath $other).Hash
foreach ($channel in @('stable', 'pilot')) {
    $pilot = $channel -eq 'pilot'
    $id = if ($pilot) { 'AvaNevis.Test' } else { 'WhisperLocal.Windows' }
    $label = if ($pilot) { 'AvaNevis Pilot' } else { 'AvaNevis' }
    $suffix = if ($pilot) { 'Pilot-' } else { '' }
    $oldHash = if ($pilot) { 'b6a66deee3c7bb5251b12efb607547a949c3a4cf4e8009d7746c0c9b5035b193' } else { '00416ca18fba9817e4d56bc70cee8ac5d50ab83d9722d6d2d0e8589c7bc61f5b' }
    $key = "HKCU:\Software\Microsoft\Windows\CurrentVersion\Uninstall\$($id)_is1"
    if (Test-Path -LiteralPath $key) { throw 'Test requires a clean user account' }
    $previous = "AvaNevis-2.0.0-Windows-x64-$($suffix)Setup.exe"
    $folder = Join-Path $work "برنامه آزمایشی $channel"
    $profile = Join-Path $work "$channel-upgrade"
    $launcher = Join-Path $folder 'AvaNevis.exe'
    $old = Join-Path $work $previous
    Receive-CheckedFile "$archiveBase/$previous" $old $oldHash
    Invoke-SilentSetup $old ($quiet + ' /TASKS=desktop /DIR="' + $folder + '"')
    Confirm-DesktopLink 'AvaNevis 2.0.0' $launcher
    Invoke-UpgradePhase before $folder $profile

    # These are the unchanged TinyASR adapter and shaders from the verified
    # public 2.0.0 installer. Their complete source is in packaging/tinyasr_cuda.
    $native = Join-Path $folder 'tinyasr-runtime'
    Confirm-FileDigest "$native/tinyasr.dll" '6dde584025bfae89637756ef0302c97edd0074b13cd6ffe832f234c12abb1073'
    Confirm-FileDigest "$native/projection.cso" 'c9a78af91c86541bb1c8b6b1a9007036b29c3638dec56e63b80b5d12c68bb92b'
    Confirm-FileDigest "$native/projection.ptx" '572ab4a8190fca9053facc6d9a480e8372e992e2bcd297afc3aadfbb96abe5b0'
    Confirm-FileDigest "$native/projection-sm75.cubin" 'f8d5d0f8d15f112d442909221eb3bef6471b5a727a93e50170e96dc484f15ed7'
    $extra = @()
    if ($pilot) { $extra += '--pilot' }
    .\.runtime\python.exe -X utf8 -B packaging/build_windows.py --iscc "$inno/ISCC.exe" --farsi-messages $messages --tinyasr-native $native --version $version --report-url $report --output $output @extra
    if ($LASTEXITCODE) { throw "Failed to build $channel installer" }
    $fileName = "AvaNevis-$version-Windows-x64-$($suffix)Setup.exe"
    $setup = Join-Path $output $fileName
    $hash = (Get-FileHash -LiteralPath $setup).Hash.ToLowerInvariant()
    $checksums += "$hash  $fileName"

    # No /DIR here. The upgrade must discover and preserve the original path.
    Invoke-SilentSetup $setup ($quiet + ' /TASKS=desktop')
    if ((Get-ItemProperty -LiteralPath $key).DisplayVersion -ne $version) { throw 'Wrong registered version' }
    if ((Get-Item -LiteralPath $launcher).VersionInfo.FileVersion -ne "$version.0") { throw 'Wrong installed version' }
    if ((Get-Content -LiteralPath "$folder/upgraded-version.txt" -Raw) -ne $version) { throw 'No upgrade marker' }
    Confirm-DesktopLink "$label $version" $launcher
    if (Test-Path -LiteralPath (Join-Path $desktop 'AvaNevis 2.0.0.lnk')) {
        throw 'Stale shortcut after upgrade in a Persian directory'
    }
    Confirm-FileDigest $other $otherHash
    Invoke-UpgradePhase after $folder $profile
    Invoke-UpgradePhase reopen $folder $profile

    # Install again at the same version. Never re-prompt for acknowledged changes.
    Invoke-SilentSetup $setup ($quiet + ' /TASKS=desktop')
    Invoke-UpgradePhase reopen $folder $profile
    if (!$pilot) {
        python -B tests/desktop_media.py --program $folder --profile "$work/media" --sample $sample
        if ($LASTEXITCODE) { throw 'Media test failed' }
    }
    Write-Host "Verified $channel $version, old job, title, edits, audio, preferences, downloads and reinstall."
}
Confirm-DesktopLink "AvaNevis $version" "$work\برنامه آزمایشی stable\AvaNevis.exe"
Confirm-DesktopLink "AvaNevis Pilot $version" "$work\برنامه آزمایشی pilot\AvaNevis.exe"
python -B tests/desktop_models.py --program "$work\برنامه آزمایشی stable" --profile "$work/models-profile" --samples $fixtures --download persian arabic shiva rizeh rasa givia v5 nava
if ($LASTEXITCODE) { throw 'Installed language and model checks failed' }
python -B tests/desktop_extended.py --program "$work\برنامه آزمایشی stable" --profile "$work/extended-profile" --sample $sample --minutes 5 --prepare-speakers
if ($LASTEXITCODE) { throw 'Speaker limits and long input failed' }
# Exercise actual uninstall in the two disposable installations only. Install
# again at the same path and prove the edited job can still be opened.
foreach ($channel in @('pilot', 'stable')) {
    $pilot = $channel -eq 'pilot'
    $id = if ($pilot) { 'AvaNevis.Test' } else { 'WhisperLocal.Windows' }
    $label = if ($pilot) { 'AvaNevis Pilot' } else { 'AvaNevis' }
    $suffix = if ($pilot) { 'Pilot-' } else { '' }
    $folder = Join-Path $work "برنامه آزمایشی $channel"
    $profile = Join-Path $work "$channel-upgrade"
    $uninstaller = @(Get-ChildItem -LiteralPath $folder -Filter 'unins*.exe' -File)
    if ($uninstaller.Count -ne 1 -or $uninstaller[0].Directory.FullName -ne $folder) {
        throw 'Expected a single disposable uninstaller'
    }
    $key = "HKCU:\Software\Microsoft\Windows\CurrentVersion\Uninstall\$($id)_is1"
    if ((Get-ItemProperty -LiteralPath $key).InstallLocation.TrimEnd('\') -ne $folder) {
        throw 'Uninstall registration belongs to another installation'
    }
    Invoke-SilentSetup $uninstaller[0].FullName '/VERYSILENT /SUPPRESSMSGBOXES /NORESTART'
    if ((Test-Path -LiteralPath "$folder/AvaNevis.exe") -or (Test-Path -LiteralPath $key) -or
        (Test-Path -LiteralPath (Join-Path $desktop "$label $version.lnk"))) {
        throw "Uninstall did not remove the $channel program, shortcut or registration"
    }
    Confirm-FileDigest $other $otherHash
    Confirm-FileDigest "$folder/models/tinyasr-en-fa/en-fa.tzf.gz" '026ec5da9f9eede7619f2c18e1fe2766a389dd6368f998572d2edc7cb9e36411'
    if ($pilot) { Confirm-DesktopLink "AvaNevis $version" "$work\برنامه آزمایشی stable\AvaNevis.exe" }
    $setup = Join-Path $output "AvaNevis-$version-Windows-x64-$($suffix)Setup.exe"
    Invoke-SilentSetup $setup ($quiet + ' /TASKS=desktop /DIR="' + $folder + '"')
    Confirm-DesktopLink "$label $version" "$folder\AvaNevis.exe"
    Invoke-UpgradePhase reopen $folder $profile
    Write-Host "Verified $channel uninstall and fresh installation with preserved user data and models."
}
$checksums | Set-Content -LiteralPath (Join-Path $output 'SHA256SUMS.txt') -Encoding ascii
