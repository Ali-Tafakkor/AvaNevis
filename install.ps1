param([switch]$SkipModelCheck)

$ErrorActionPreference = "Stop"

$Runtime = Join-Path $PSScriptRoot ".runtime"
$Python = Join-Path $Runtime "python.exe"
$PackagePath = Join-Path $PSScriptRoot ".venv\Lib\site-packages"
$env:UV_CACHE_DIR = Join-Path $PSScriptRoot ".uv-cache"
$env:UV_HTTP_TIMEOUT = "600"
$env:UV_CONCURRENT_DOWNLOADS = "8"
$env:HF_HOME = Join-Path $PSScriptRoot ".hf-cache"
$env:HF_HUB_DOWNLOAD_TIMEOUT = "600"
$env:HF_HUB_DISABLE_XET = "1"

if (-not (Test-Path -LiteralPath $Python) -or -not (Test-Path -LiteralPath (Join-Path $Runtime "python313.zip"))) {
    $ArchiveName = "python-3.13.17-embed-amd64.zip"
    $ArchiveHash = "9E35319BFFEDAB8B36AD44D8F377CB4F1733BCEC257A0B6D04D94F01486DDB38"
    $Archive = Join-Path ([System.IO.Path]::GetTempPath()) ("whisper-" + [guid]::NewGuid() + ".zip")
    try {
        Invoke-WebRequest -Uri "https://www.python.org/ftp/python/3.13.17/$ArchiveName" `
            -UseBasicParsing -TimeoutSec 60 -OutFile $Archive
        if ((Get-FileHash -LiteralPath $Archive -Algorithm SHA256).Hash -ne $ArchiveHash) {
            throw "پوشهٔ اجرا آماده نشد. هش بستهٔ پایتون با نسخهٔ رسمی مطابقت ندارد."
        }
        Expand-Archive -LiteralPath $Archive -DestinationPath $Runtime -Force
    } finally {
        if (Test-Path -LiteralPath $Archive) {
            Remove-Item -LiteralPath $Archive
        }
    }
}

# The embeddable runtime uses paths relative to itself, including the existing packages.
@("python313.zip", ".", "..", "..\.venv\Lib\site-packages") |
    Set-Content -LiteralPath (Join-Path $Runtime "python313._pth") -Encoding ASCII

& $Python -B -c "import av, faster_whisper, flask, fpdf, httpx, huggingface_hub, pypdf, socksio, uharfbuzz, waitress, wasmtime"
if ($LASTEXITCODE -eq 0) {
    & $Python -c "from sherpa_onnx import OfflineRecognizer"
}
if ($LASTEXITCODE -ne 0) {
    $UvCommand = Get-Command uv -CommandType Application -ErrorAction SilentlyContinue
    if (-not $UvCommand) {
        throw "برای نصب یا تعمیر بسته‌های پایتون، uv را نصب کنید و دوباره install.ps1 را اجرا کنید."
    }
    $Requirements = Join-Path $PSScriptRoot "requirements.txt"
    & $UvCommand.Source pip install --python $Python --target $PackagePath -r $Requirements
    if ($LASTEXITCODE -ne 0) {
        throw "نصب بسته‌های پایتون کامل نشد."
    }
}

if ($SkipModelCheck) {
    Write-Host "محیط پایتون برای ساخت آوانویس آماده است." -ForegroundColor Green
    return
}

& $Python (Join-Path $PSScriptRoot "verify_install.py")
if ($LASTEXITCODE -ne 0) {
    throw "بررسی نصب آوانویس ناموفق بود."
}

Write-Host "نصب کامل شد. برای اجرا روی Open-Whisper.cmd دوبار کلیک کنید." -ForegroundColor Green
