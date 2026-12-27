param(
    [Parameter(Mandatory)][string]$Output,
    [string]$Python = "python.exe",
    [string]$MakeNsis = "makensis.exe"
)
$ErrorActionPreference = 'Stop'
$repo = (Resolve-Path "$PSScriptRoot/../..").Path
$dir = (New-Item -Force -ItemType Directory -Path $Output).FullName
Push-Location $repo
try {
    & $Python -m PyInstaller --noconfirm --windowed --onefile --noupx --hidden-import pystray._win32 `
        --add-data "$repo/scripts/remote_executor/browser.cjs:scripts/remote_executor" `
        --add-data "$repo/infra/local-execution/Dockerfile:infra/local-execution" `
        --name InsightOps --paths $repo --distpath $dir --workpath "$dir/build" --specpath "$dir/build" "$PSScriptRoot/entry.py"
    if ($LASTEXITCODE) { throw "PyInstaller failed" }
    $job = Start-Process "$dir/InsightOps.exe" -ArgumentList '--self-test' -PassThru -WindowStyle Hidden
    if (!$job.WaitForExit(60000) -or $job.ExitCode) { throw "GUI self-test failed" }
    $version = & $Python -c "from scripts.remote_executor.updates import VERSION; print(VERSION)"
    if ($LASTEXITCODE) { throw "Missing desktop version" }
    & $MakeNsis /INPUTCHARSET UTF8 "/DVERSION=$version" "/DOUTPUT=$dir" "/DMANUAL=$repo\docs\manual\remote-executor.md" "$PSScriptRoot/windows.nsi"
    if ($LASTEXITCODE) { throw "NSIS failed" }
    Get-FileHash "$dir/InsightOps.exe","$dir/InsightOps-Setup.exe" | ForEach-Object {
        "$($_.Hash.ToLower())  $(Split-Path -Leaf $_.Path)"
    } | Set-Content -Encoding ascii "$dir/SHA256SUMS"
} finally {
    Pop-Location
}
