$ErrorActionPreference = "Stop"

$Python = Join-Path $PSScriptRoot ".runtime\python.exe"
$Address = "http://127.0.0.1:7860"
$LogDir = Join-Path $PSScriptRoot "logs"
$StartupLog = Join-Path $LogDir "startup-error.log"

function Test-WhisperReady {
    try {
        $Health = Invoke-RestMethod -Uri "$Address/api/health" -UseBasicParsing -TimeoutSec 2
        return $Health.ok -eq $true -and $Health.service -eq "local-whisper"
    } catch {
        return $false
    }
}

try {
    # A second click waits for the first launch and reuses its server.
    $LaunchLock = [System.Threading.Mutex]::new($false, "Local\WhisperLauncher-7860")
    try {
        try {
            $HasLock = $LaunchLock.WaitOne([TimeSpan]::FromSeconds(40))
        } catch [System.Threading.AbandonedMutexException] {
            $HasLock = $true
        }
        if (-not $HasLock) {
            throw "راه‌اندازی آوانویس هنوز پایان نیافته است. چند ثانیه دیگر دوباره روی راه‌انداز کلیک کنید."
        }

        if (-not (Test-WhisperReady)) {
            if (-not (Test-Path -LiteralPath $Python -PathType Leaf)) {
                throw "پایتون محلی پروژه پیدا نشد. برای تعمیر برنامه install.ps1 را اجرا کنید."
            }

            New-Item -ItemType Directory -Path $LogDir -Force | Out-Null
            $Server = Start-Process -FilePath $Python -ArgumentList "app.py" `
                -WorkingDirectory $PSScriptRoot -WindowStyle Hidden `
                -RedirectStandardError $StartupLog -PassThru
            $Elapsed = [System.Diagnostics.Stopwatch]::StartNew()
            do {
                Start-Sleep -Milliseconds 300
                if ($Server.HasExited) {
                    throw "سرور آوانویس هنگام راه‌اندازی متوقف شد. گزارش اجرا: $StartupLog"
                }
                $Ready = Test-WhisperReady
            } until ($Ready -or $Elapsed.Elapsed.TotalSeconds -ge 30)

            if (-not $Ready) {
                throw "سرور آوانویس در زمان انتظار پاسخ نداد. گزارش اجرا: $StartupLog"
            }
        }
    } finally {
        if ($HasLock) {
            $LaunchLock.ReleaseMutex()
        }
        $LaunchLock.Dispose()
    }

    Start-Process -FilePath $Address
} catch {
    Write-Host $_.Exception.Message -ForegroundColor Red
    exit 1
}
