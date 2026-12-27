param(
    [Parameter(Mandatory)][string]$Output,
    [string]$Python = "python.exe",
    [string]$MakeNsis = "makensis.exe",
    [ValidatePattern('^[A-Fa-f0-9]{40}$')][string]$SigningThumbprint,
    [string]$TimestampServer,
    [ValidateSet('CurrentUser','LocalMachine')][string]$CertificateStore = 'CurrentUser',
    [switch]$RequireTrustedSignature
)
$ErrorActionPreference = 'Stop'
if ($RequireTrustedSignature -and (!$SigningThumbprint -or !$TimestampServer)) {
    throw "Trusted release requires a signing thumbprint and timestamp server."
}
if ($TimestampServer -and (!$SigningThumbprint -or $TimestampServer -notmatch '^https?://[^\s]+$')) {
    throw "Specify a signing thumbprint and HTTP(S) timestamp URL."
}
if ($SigningThumbprint) {
    $certificate = Get-Item -LiteralPath "Cert:\$CertificateStore\My\$SigningThumbprint"
    $now = Get-Date
    $eku = $certificate.Extensions | Where-Object { $_.Oid.Value -eq '2.5.29.37' }
    if (!$certificate.HasPrivateKey -or $certificate.NotBefore -gt $now -or $certificate.NotAfter -le $now -or
        !$eku -or '1.3.6.1.5.5.7.3.3' -notin $eku.EnhancedKeyUsages.Value -or !$certificate.Verify()) {
        throw "A valid trusted code signing certificate and its private key are required."
    }
}
function Set-InsightOpsSignature([string]$Binary) {
    if (!$SigningThumbprint) { return }
    $options = @{FilePath=$Binary; Certificate=$certificate; HashAlgorithm='SHA256'}
    if ($TimestampServer) { $options.TimestampServer = $TimestampServer }
    Set-AuthenticodeSignature @options | Out-Null
    $signature = Get-AuthenticodeSignature -LiteralPath $Binary
    if ($signature.Status -ne 'Valid' -or $signature.SignerCertificate.Thumbprint -ne $SigningThumbprint -or
        ($TimestampServer -and !$signature.TimeStamperCertificate)) {
        throw "Authenticode verification failed for $Binary"
    }
}
$repo = (Resolve-Path "$PSScriptRoot/../..").Path
$dir = (New-Item -Force -ItemType Directory -Path $Output).FullName
Push-Location $repo
try {
    & $Python -c "import PyInstaller, pystray, requests, tkinter; from PIL import Image, ImageDraw; from scripts.remote_executor.desktop import Desktop; from scripts.remote_executor.updates import verify"
    if ($LASTEXITCODE) { throw "Desktop imports failed. Install scripts/remote_executor/requirements.txt and PyInstaller in the selected Python environment." }
    $staging = (New-Item -ItemType Directory -Force -Path (Join-Path $dir 'build/staging')).FullName
    & $Python -m PyInstaller --clean --noconfirm --windowed --onefile --noupx --hidden-import pystray._win32 `
        --add-data "$repo/scripts/remote_executor/browser.cjs:scripts/remote_executor" `
        --add-data "$repo/infra/local-execution/Dockerfile:infra/local-execution" `
        --name InsightOps --paths $repo --distpath $staging --workpath "$dir/build" --specpath "$dir/build" "$PSScriptRoot/entry.py"
    if ($LASTEXITCODE) { throw "PyInstaller failed" }
    Set-InsightOpsSignature "$staging/InsightOps.exe"
    $job = Start-Process "$staging/InsightOps.exe" -ArgumentList '--self-test' -PassThru -WindowStyle Hidden
    if (!$job.WaitForExit(60000) -or $job.ExitCode) { throw "GUI self-test failed. Check $staging/InsightOps.self-test.log" }
    $version = & $Python -c "from scripts.remote_executor.updates import VERSION; print(VERSION)"
    if ($LASTEXITCODE) { throw "Missing desktop version" }
    & $MakeNsis /INPUTCHARSET UTF8 "/DVERSION=$version" "/DOUTPUT=$staging" "/DMANUAL=$repo\docs\manual\remote-executor.md" "$PSScriptRoot/windows.nsi"
    if ($LASTEXITCODE) { throw "NSIS failed" }
    Set-InsightOpsSignature "$staging/InsightOps-Setup.exe"
    foreach ($file in 'InsightOps.exe','InsightOps-Setup.exe') {
        Copy-Item -LiteralPath (Join-Path $staging $file) -Destination (Join-Path $dir $file) -Force
    }
    Get-FileHash "$dir/InsightOps.exe","$dir/InsightOps-Setup.exe" | ForEach-Object {
        "$($_.Hash.ToLower())  $(Split-Path -Leaf $_.Path)"
    } | Set-Content -Encoding ascii "$dir/SHA256SUMS"
} finally {
    Pop-Location
}
