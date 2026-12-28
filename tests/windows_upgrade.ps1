# Run only on an ephemeral GitHub-hosted Windows machine. Both installers use HKCU.
$ErrorActionPreference = 'Stop'
if ($env:GITHUB_ACTIONS -ne 'true' -or $env:RUNNER_ENVIRONMENT -ne 'github-hosted' -or
    $env:RUNNER_OS -ne 'Windows' -or !$env:RUNNER_TEMP) {
    throw 'This installer test requires an isolated, hosted Windows runner.'
}
$work = Join-Path $env:RUNNER_TEMP 'avanevis-qa'
$null = New-Item -ItemType Directory -Path $work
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
    $link = Join-Path ([Environment]::GetFolderPath('DesktopDirectory')) "$Shortcut.lnk"
    if (!(Test-Path -LiteralPath $link -PathType Leaf)) { throw "Missing $Shortcut" }
    $shell = New-Object -ComObject WScript.Shell
    if ($shell.CreateShortcut($link).TargetPath -ne $Target) { throw "Wrong desktop shortcut for $Shortcut" }
}

# Fetch the compiler and its Persian translation at the same reviewed revision.
$compiler = Join-Path $work 'inno-setup.exe'
Receive-CheckedFile 'https://github.com/jrsoftware/issrc/releases/download/is-7_1_1/innosetup-7.1.1-x64.exe' $compiler '8a5a6711c3766a6e5fb74f280ba0e3551e719ce94538d901fdbd1f8f9920b3f0'
Receive-CheckedFile 'https://raw.githubusercontent.com/jrsoftware/issrc/is-7_1_1/Files/Languages/Unofficial/Farsi.isl' $messages '9d8c569388478d71702ac9e17461f24f1842b9ac1ee6cc146ba6d14964e66520'
$quiet = '/VERYSILENT /SUPPRESSMSGBOXES /NORESTART /SP-'
Invoke-SilentSetup $compiler ($quiet + ' /CURRENTUSER /NOICONS /DIR="' + $inno + '"')

# Generate test speech in place, not from a developer's microphone or documents.
$voice = Join-Path $work 'espeak-ng.msi'
Receive-CheckedFile 'https://github.com/espeak-ng/espeak-ng/releases/download/1.52.0/espeak-ng.msi' $voice '7f673c709ea5dd579d3b5ebb98688cc575328a6ab7438d2bc405b88cedaeafb9'
Invoke-SilentSetup 'msiexec.exe' ('/a "' + $voice + '" /qn /norestart TARGETDIR="' + (Join-Path $work 'voice') + '"')
$synth = (Get-ChildItem (Join-Path $work 'voice') -Recurse -Filter 'espeak-ng.exe' | Select-Object -First 1).FullName
$raw = Join-Path $work 'voice.wav'
$sample = Join-Path $work 'sample.wav'
$line = Join-Path $work 'sample.txt'
'سلام. امروز می‌خواهیم صدای فارسی را به متن تبدیل کنیم. آوانویس گفتار را از میکروفون می‌شنود و متن را در برنامه نشان می‌دهد.' | Set-Content -LiteralPath $line -Encoding utf8
& $synth -v fa -s 125 -w $raw -b 1 -f $line
if ($LASTEXITCODE) { throw 'Test speech synthesis failed' }
& $env:FFMPEG_BINARY -hide_banner -loglevel error -i $raw -ar 16000 -ac 1 -c:a pcm_s16le $sample
if ($LASTEXITCODE) { throw 'Test speech resampling failed' }

$checksums = @()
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
$checksums | Set-Content -LiteralPath (Join-Path $output 'SHA256SUMS.txt') -Encoding ascii
