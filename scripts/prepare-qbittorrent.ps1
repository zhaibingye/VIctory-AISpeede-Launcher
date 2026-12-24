# Fetch Enhanced Edition's pinned GitHub x64 NSIS asset; never run it.
# Offline: put the exact installer in .build-tools\downloads and re-run.
[CmdletBinding()]
param([string]$SevenZip)

$ErrorActionPreference = 'Stop'
. "$PSScriptRoot/deps-common.ps1"
$root = Split-Path $PSScriptRoot -Parent
if (!$SevenZip -and (Test-Path -LiteralPath "$root/.build-tools/7zip/7z.exe" -PathType Leaf)) {
    $SevenZip = "$root/.build-tools/7zip/7z.exe"
}
if (!$SevenZip) {
    $cmd = Get-Command 7z.exe -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($cmd) { $SevenZip = $cmd.Source } else { $SevenZip = Join-Path $env:ProgramFiles '7-Zip/7z.exe' }
}
if (-not (Test-Path -LiteralPath $SevenZip -PathType Leaf)) {
    throw 'Install 7-Zip for the build or supply -SevenZip with the path to 7z.exe.'
}

$version = '5.3.1.10'
$name = "qbittorrent_enhanced_${version}_x64_setup.exe"
$release = "https://github.com/c0re100/qBittorrent-Enhanced-Edition/releases/download/release-$version"
# GitHub release asset 805790086. Get-CheckedFile verifies cache hits as well as downloads.
$hash = 'c25898b2ef4b7d1384b1ce1fa6a072bec6ff7566d08242928aca9e9d1aab4de2'
$archive = Get-CheckedFile (Join-Path $root ".build-tools/downloads/$name") $hash @("$release/$name")

$out = Join-Path $root 'build/qbittorrent'
$stage = "$out.$([Guid]::NewGuid().ToString('N'))"
try {
    $null = New-Item -ItemType Directory -Force -Path $stage
    # This release has no app DLLs; all DLLs under $PLUGINSDIR are installer-only.
    # Keep the full runtime, not NSIS plugins, the installer or the debug PDB.
    & $SevenZip x -y "-o$stage" $archive qbittorrent.exe qt.conf 'translations\*.qm' | Out-Host
    if ($LASTEXITCODE -ne 0) { throw "7-Zip extraction failed ($LASTEXITCODE)." }
    foreach ($file in 'qbittorrent.exe', 'qt.conf', 'translations/qtbase_zh_CN.qm') {
        if (-not (Test-Path -LiteralPath "$stage/$file" -PathType Leaf)) { throw "Missing EE runtime file: $file" }
    }
    if (@(Get-ChildItem -LiteralPath "$stage/translations" -File -Filter '*.qm').Count -ne 36) {
        throw 'Incomplete translation set in pinned EE installer.'
    }
    if (Test-Path -LiteralPath $out) { Remove-Item -LiteralPath $out -Recurse -Force }
    Move-Item -LiteralPath $stage -Destination $out
} finally {
    if (Test-Path -LiteralPath $stage) { Remove-Item -LiteralPath $stage -Recurse -Force }
}
Write-Host "Staged verified qBittorrent Enhanced Edition $version (x64) in $out"
