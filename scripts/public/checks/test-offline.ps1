#Requires -Version 5.1
# Test only a trusted local output from ../package.ps1; never extract arbitrary Internet ZIPs here.
# Does not run the launcher, downloader or any native tool, connect to peers, or touch an existing profile.
[CmdletBinding()]
param()
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot/../support/EE-Runtime.ps1"
$root = [IO.Path]::GetFullPath("$PSScriptRoot/../../..")
$java = Join-Path (& "$root/scripts/prepare-jdk.ps1" -InfoOnly).Home 'bin/java.exe'
$versionFile = "$root/src/main/resources/launcher-version.txt"
Assert-PlainPath $versionFile
$version = [IO.File]::ReadAllText($versionFile).Trim()
if ($version -notmatch '^(0|[1-9][0-9]{0,8})(\.(0|[1-9][0-9]{0,8})){2}$') { throw 'Invalid launcher-version.txt' }
$zip = "$root/build/public-release/VIctoryLauncher-v$version-windows-x64.zip"
foreach ($p in $java,$zip) { Assert-PlainPath $p; if (![IO.File]::Exists($p)) { throw "Missing test input: $p" } }
$work = Join-Path "$root/build" ('public-test-' + [guid]::NewGuid().ToString('N'))
Assert-PlainPath $work
$null = New-Item $work -ItemType Directory
$local = $env:LOCALAPPDATA
try {
    $ee = Get-EEPins $root; $crt = Get-CRTPins $root
    $pkg = [IO.Compression.ZipFile]::OpenRead($zip)
    try {
        $tools = @($pkg.Entries.FullName | Where-Object { $_.StartsWith('VIctoryLauncher/tools/') } | ForEach-Object { $_.Substring('VIctoryLauncher/tools/'.Length) })
        $required = @($ee.Keys)+@($crt.Keys)+@('gpu-probe.exe','larp-profile.exe','launch-game.exe','private-qbit.dll','unpack.exe','7z.dll')
        if ((Compare-Object -CaseSensitive $required $tools) -or ($pkg.Entries.FullName -match '(Prepare-Downloader|\.pdb$|/\$PLUGINSDIR/|/launcher\.properties$)')) { throw 'Wrong public ZIP (thin, stale or unexpected tools)' }
    } finally { $pkg.Dispose() }
    [IO.Compression.ZipFile]::ExtractToDirectory($zip,$work)
    $image = [IO.Path]::GetFullPath("$work/VIctoryLauncher")
    if ((Get-FileHash -LiteralPath "$image/tools/7z.dll").Hash -ne '500DB9EB17F3C21B729BA41DD02ECFE1823DA05028C7E4BA129084CC74CC364E') { throw 'Unexpected 7-Zip runtime.' }
    & "$PSScriptRoot/../support/Launcher-Manifest.ps1" -Executable "$image/VIctoryLauncher.exe" -CheckOnly
    Assert-PinnedFiles "$image/tools" $ee; Assert-PinnedFiles "$image/tools" $crt
    $env:LOCALAPPDATA = [IO.Path]::GetFullPath("$work/test-local")
    & $java '-Djava.awt.headless=true' '-Dfile.encoding=UTF-8' -cp "$image/app/*" "$PSScriptRoot/CheckLocalImport.java" $image $version
    if ($LASTEXITCODE) { throw 'Packaged launcher runtime check failed.' }
    Write-Host 'PASS: offline full ZIP inventory, hashes, launcher runtime verification and local import.'
} finally {
    $env:LOCALAPPDATA = $local
    function Assert-PlainTree($dir) {
        foreach ($item in (Get-ChildItem -LiteralPath $dir -Force)) {
            if ($item.Attributes -band [IO.FileAttributes]::ReparsePoint) { throw "Refusing cleanup across link: $($item.FullName)" }
            if ($item.PSIsContainer) { Assert-PlainTree $item.FullName }
        }
    }
    Assert-PlainPath $work; Assert-PlainTree $work
    Remove-Item -LiteralPath $work -Recurse -Force
}
