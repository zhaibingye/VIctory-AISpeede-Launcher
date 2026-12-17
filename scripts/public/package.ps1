#Requires -Version 5.1
<#
.SYNOPSIS
Create ONLY the full public Windows x64 ZIP. No dist input, network fetch, installer or launcher run.
.NOTES
Run from a trusted checkout/cache using 64-bit PowerShell, x64 MSVC + Windows SDK, tar.exe,
.build-tools/downloads/OpenJDK17U-jdk_x64_windows_hotspot_17.0.21.1_2.zip (see ../prepare-jdk.ps1),
and the prewarmed Gradle 8.8 wrapper/dependency cache (gradlew.bat verifyPackageInput).
See BUILD.md for pinned EE/CRT inputs, archive recovery and preflight. Never replaces an earlier release.
#>
[CmdletBinding()]
param([switch]$PreflightOnly, [string]$PortableZip, [string]$PortableSha256, [string]$RawArtifact, [string]$VSIX, [string]$SevenZip)
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot/support/EE-Runtime.ps1"
. "$PSScriptRoot/support/Launcher-Image.ps1"
# Resolve user-supplied input paths before entering the isolated build directory.
foreach ($key in 'PortableZip','RawArtifact','VSIX','SevenZip') {
    $value = Get-Variable -Name $key -ValueOnly
    if ($value) { Set-Variable -Name $key -Value $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($value) }
}
$root = Split-Path (Split-Path $PSScriptRoot -Parent) -Parent
$name = 'VIctoryLauncher'
$versionFile = "$root/src/main/resources/launcher-version.txt"
Assert-PlainPath $versionFile
$version = [IO.File]::ReadAllText($versionFile).Trim()
if ($version -notmatch '^(0|[1-9][0-9]{0,8})(\.(0|[1-9][0-9]{0,8})){2}$') { throw 'Invalid launcher-version.txt' }
$zipName = "$name-v$version-windows-x64.zip"
$dest = "$root/build/public-release/$zipName"
if ($env:OS -ne 'Windows_NT' -or ![Environment]::Is64BitProcess) { throw 'Requires 64-bit Windows PowerShell on x64.' }
Assert-PlainPath $dest
if (!$PreflightOnly -and (Test-Path -LiteralPath $dest)) { throw "Move the previous ZIP before building: $dest" }
$jdkArchive = "$root/.build-tools/downloads/OpenJDK17U-jdk_x64_windows_hotspot_17.0.21.1_2.zip"
$jdkHash = 'eafba0944f777abdc74d5aad16049c9b5a1275b6ce99e2939ba9f7f3e6f08c87'
Assert-PlainPath $jdkArchive
if (!$PreflightOnly -and (Get-FileHash -LiteralPath $jdkArchive).Hash -ne $jdkHash) { throw 'Incorrect cached Temurin archive.' }
$gradleHome = if ($env:GRADLE_USER_HOME) { $env:GRADLE_USER_HOME } else { "$env:USERPROFILE/.gradle" }
# Do not call the wrapper here: its bootstrap can download a distribution even with --offline.
$gradle = "$gradleHome/wrapper/dists/gradle-8.8-bin/dl7vupf4psengwqhwktix4v1/gradle-8.8/bin/gradle.bat"
Assert-PlainPath $gradle
if (!$PreflightOnly -and ![IO.File]::Exists($gradle)) { throw 'Missing cached Gradle 8.8 wrapper distribution; see this script header.' }

function Copy-Plain([string]$From, [string]$To) {
    Assert-PlainPath $From; Assert-PlainPath $To
    $null = [IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName($To))
    [IO.File]::Copy($From, $To, $false)
}
# Check before descending (Get-ChildItem -Recurse followed by a check is too late on a junction).
function Get-PlainFiles([string]$Dir) {
    foreach ($item in (Get-ChildItem -Force -LiteralPath $Dir)) {
        if ($item.Attributes -band [IO.FileAttributes]::ReparsePoint) { throw "Unexpected link: $($item.FullName)" }
        if ($item.PSIsContainer) { Get-PlainFiles $item.FullName } else { $item }
    }
}
function Get-StreamDigest($stream) {
    $sha = [Security.Cryptography.SHA256]::Create()
    try { [BitConverter]::ToString($sha.ComputeHash($stream)).Replace('-','').ToLowerInvariant() }
    finally { $sha.Dispose() }
}
function Require-SameList([string[]]$Expected, [string[]]$Actual, $label) {
    $diff = Compare-Object -CaseSensitive -ReferenceObject $Expected -DifferenceObject $Actual
    if ($diff) { throw "Unexpected $label inventory: $($diff | Out-String)" }
}
$jdkModules = Get-LauncherModules
$resources = @('launcher-version.txt', 'bundles.txt', 'vodka-runtimes.txt', 'apply-update.ps1','ee-ci-runtime.sha256','tracker.txt','donate/wx.png','donate/zfb.jpg','icons/launcher.svg','community/qq-group.png','icons/mark-github-24.svg','icons/octicons-LICENSE.txt')
$helpers = Get-LauncherHelpers
Assert-PlainPath "$root/.build-tools/7zip/7z.dll"
Assert-PlainPath "$root/.build-tools/7zip/src/CPP/7zip/Archive/IArchive.h"
$notices = @('Apache-2.0.txt','JVM-SOURCES.tsv','kotlin-boost_LICENSE.txt','kotlin-COPYRIGHT.txt','kotlin-guava_license.txt','kotlin-gwt_license.txt','kotlin-threetenbp_license.txt','kotlinx-atomicfu-NOTICE.txt','kotlinx-coroutines-NOTICE.txt','kotlinx-serialization-NOTICE.txt','qBittorrent-AUTHORS.txt','qBittorrent-COPYING.GPLv2.txt','qBittorrent-COPYING.GPLv3.txt','qBittorrent-COPYING.txt','README.txt','skia-LICENSE.txt','skiko-NOTICE.txt','SOURCES.md') + @(
    'd3d12allocator-LICENSE.txt','expat-COPYING.txt','harfbuzz-COPYING.txt','icu-LICENSE.txt','libjpeg-turbo-LICENSE.md','libjpeg-turbo-README.ijg','libpng-LICENSE.txt','libwebp-COPYING.txt','libwebp-PATENTS.txt','README.txt','skia-expat-adapter-LICENSE.txt','skia-harfbuzz-adapter-LICENSE.txt','skia-wuffs-adapter-LICENSE.txt','zlib-LICENSE.txt' | ForEach-Object { "skia/$_" }
)
$assets = @('PUBLIC-PACKAGE.txt')
$notices += '7zip-LICENSE.txt'
$msvcNotices = @('MSVC-NOTICE.txt','MSVC-V14-LICENSE.txt','msvc-redist.sha256')
$ee = Get-EEPins $root; $crt = Get-CRTPins $root
$allRuntime = @($ee.Keys) + @($crt.Keys)
$oldJava = $env:JAVA_HOME
$work = [IO.Path]::GetFullPath("$root/build/public-$([guid]::NewGuid().ToString('N').Substring(0,12))")
Assert-PlainPath $work
$null = New-Item -ItemType Directory -Path $work
Push-Location -LiteralPath $work
try {
    $project = "$work/project"; $inputDir = "$project/build/package-input"
    $image = [IO.Path]::GetFullPath("$work/image/$name")
    $eeStage = [IO.Path]::GetFullPath("$work/ee")
    Stage-PublicEE $root $eeStage $ee $crt $PortableZip $PortableSha256 $RawArtifact $VSIX $SevenZip
    Require-SameList $allRuntime @((Get-PlainFiles $eeStage) | ForEach-Object { $_.FullName.Substring($eeStage.Length+1).Replace('\','/') }) 'EE/CRT staging'
    Assert-PublicImports $eeStage $ee $crt
    if ($PreflightOnly) { Write-Host "PASS: $($ee.Count) upstream files + $($crt.Count) Microsoft DLLs verified; no app image or release ZIP built."; return }
    # Isolated build tree: no old class/resource/object files, app image, global user prefs or downloads.
    foreach ($rel in 'build.gradle','settings.gradle','scripts/build-native.ps1','scripts/MakeLauncherIcon.java','native/win-handle.h','native/gpu-probe.cpp','native/larp-profile.cpp','native/launch-game.cpp','native/private-qbit.cpp') { Copy-Plain "$root/$rel" "$project/$rel" }
    $kt = 'src/main/kotlin/launcher'; Assert-PlainPath "$root/$kt"
    foreach ($src in (Get-ChildItem -LiteralPath "$root/$kt" -File -Filter *.kt)) { Copy-Plain $src.FullName "$project/$kt/$($src.Name)" }
    foreach ($rel in $resources) { Copy-Plain "$root/src/main/resources/$rel" "$project/src/main/resources/$rel" }
    foreach ($rel in 'docs/getting-started.md','docs/controls/README.md','docs/controls/vodka.md','docs/controls/larpcity.md','docs/controls/gamepad.md','docs/controls/flight.md') {
        Copy-Plain "$root/$rel" "$project/$rel"
    }
    & "$env:SystemRoot/System32/tar.exe" -xf $jdkArchive -C $work
    if ($LASTEXITCODE) { throw 'Verified Temurin archive did not extract.' }
    $jdk = "$work/jdk-17.0.21.1+2"; $env:JAVA_HOME = $jdk
    & $gradle -p $project --offline --no-daemon --no-build-cache --console=plain '-Porg.gradle.java.installations.auto-download=false' '-Pkotlin.compiler.execution.strategy=in-process' verifyPackageInput
    if ($LASTEXITCODE) { throw 'Offline Gradle verifyPackageInput failed.' }
    Assert-PlainPath "$root/third-party-notices/JVM-SOURCES.tsv"
    $deps = @(Import-Csv -LiteralPath "$root/third-party-notices/JVM-SOURCES.tsv" -Delimiter "`t")
    if ($deps.Count -ne 47) { throw 'Expected 47 pinned dependency jars.' }
    $jars = @('launcher.jar') + $deps.jar
    Require-SameList $jars @((Get-PlainFiles $inputDir).Name) 'Gradle input'
    foreach ($row in $deps) {
        if ($row.jar -notmatch '^[a-zA-Z0-9._-]+\.jar$' -or (Get-FileHash -LiteralPath "$inputDir/$($row.jar)").Hash -ne $row.binary_sha256) { throw "Invalid dependency jar: $($row.jar)" }
    }
    # Pin the manifest INSIDE the freshly compiled jar; not an adjacent user-editable checksum list.
    $jarCheck = [IO.Compression.ZipFile]::OpenRead("$inputDir/launcher.jar")
    try {
        $entries = @($jarCheck.Entries | Where-Object FullName -ceq 'ee-ci-runtime.sha256')
        if ($entries.Count -ne 1) { throw 'Missing/duplicate EE inventory in launcher.jar.' }
        $stream = $entries[0].Open()
        try { if ((Get-StreamDigest $stream) -ne (Get-FileHash -LiteralPath "$root/src/main/resources/ee-ci-runtime.sha256").Hash) { throw 'Wrong EE inventory in launcher.jar.' } } finally { $stream.Dispose() }
    } finally { $jarCheck.Dispose() }
    Copy-Plain "$root/native/unpack.cpp" "$project/native/unpack.cpp"
    & "$project/scripts/build-native.ps1" -SevenZipHome "$root/.build-tools/7zip"
    & "$jdk/bin/java.exe" '-Djava.awt.headless=true' '-Dfile.encoding=UTF-8' -cp "$inputDir/*" "$project/scripts/MakeLauncherIcon.java" "$work/V.ico"
    if ($LASTEXITCODE) { throw 'Failed to render launcher icon.' }
    Assert-PlainPath "$root/NOTICE.txt"
    New-LauncherImage -Jdk $jdk -Name $name -Destination "$work/image" -InputDirectory $inputDir -Icon "$work/V.ico" -Version $version -Notice "$root/NOTICE.txt"
    foreach ($rel in $helpers) { Copy-Plain "$project/build/native/$rel" "$image/tools/$rel" }
    foreach ($rel in $allRuntime) { Copy-Plain "$eeStage/$rel" "$image/tools/$rel" }
    Assert-PinnedFiles "$image/tools" $ee; Assert-PinnedFiles "$image/tools" $crt
    # Human-readable duplicate for auditing; the launcher trusts only its embedded manifest.
    Copy-Plain "$project/src/main/resources/ee-ci-runtime.sha256" "$image/third-party-notices/ee-ci-runtime.sha256"
    foreach ($rel in $msvcNotices) { Copy-Plain "$PSScriptRoot/$rel" "$image/third-party-notices/$rel" }
    # Expanded audit-worker notices are limited to textual license/attribution records in this source subtree.
    $eeNotices = [IO.Path]::GetFullPath("$root/third-party-notices/ee-ci"); Assert-PlainPath $eeNotices
    $audited = @(Get-PlainFiles $eeNotices)
    if (!$audited.Count -or $audited.Count -gt 1000) { throw 'Missing/unexpected EE license inventory' }
    foreach ($f in $audited) {
        $rel = $f.FullName.Substring($eeNotices.Length+1).Replace('\','/')
        if ($rel -notmatch '^[A-Za-z0-9_-][A-Za-z0-9_.-]*(/[A-Za-z0-9_-][A-Za-z0-9_.-]*)*$' -or $f.Name -notmatch '(^[^.]+$|\.(txt|md|tsv|ijg)$|^LICENSE\.(Info-Zip|chromium)$)' -or $f.Length -le 0 -or $f.Length -gt 2MB) { throw "Non-notice path: ee-ci/$rel" }
        $body = [Text.Encoding]::GetEncoding(28591).GetString([IO.File]::ReadAllBytes($f.FullName))
        if ($body -match '[\x00-\x08\x0b\x0e-\x1f\x7f]') { throw "Binary/control data in notice: ee-ci/$rel" }
        $notices += "ee-ci/$rel"
    }
    foreach ($rel in $notices) { Copy-Plain "$root/third-party-notices/$rel" "$image/third-party-notices/$rel" }
    Copy-Plain "$jdk/NOTICE" "$image/third-party-notices/JDK-NOTICE"
    foreach ($rel in 'NOTICE.txt','LICENSE') { Copy-Plain "$root/$rel" "$image/$rel" }
    foreach ($rel in $assets) { Copy-Plain "$PSScriptRoot/$rel" "$image/$rel" }
    foreach ($jar in $jars) {
        if ((Get-FileHash -LiteralPath "$image/app/$jar").Hash -ne (Get-FileHash -LiteralPath "$inputDir/$jar").Hash) { throw "Packaged jar differs: $jar" }
    }
    $included = (Select-String -LiteralPath "$image/runtime/release" -Pattern '^MODULES="([^"]+)"$').Matches[0].Groups[1].Value.Split(' ')
    foreach ($module in $jdkModules.Split(',')) { if ($included -cnotcontains $module) { throw "Missing module: $module" } }
    foreach ($rel in 'runtime/legal/java.base/LICENSE','runtime/bin/server/jvm.dll','runtime/bin/awt.dll','runtime/bin/fontmanager.dll') {
        if (![IO.File]::Exists("$image/$rel")) { throw "Missing runtime file: $rel" }
    }
    $bundleDir = "$root/build/offline-bundles"
    Assert-PlainPath "$bundleDir/bundles.txt"
    Assert-PlainPath "$bundleDir/vodka-runtimes.txt"
    foreach ($file in (Get-LauncherBundles $root)) {
        Copy-Plain "$bundleDir/$file" "$image/app/bundles/$file"
        $assets += "app/bundles/$file"
    }
    # Pinned JDK/jlink file list includes the runtime configuration and module licenses.
    $files = @(Get-PlainFiles $image); $relative = @($files | ForEach-Object { $_.FullName.Substring($image.Length+1).Replace('\','/') })
    $expected = @("$name.exe", "app/$name.cfg", 'app/.jpackage.xml','NOTICE.txt','LICENSE','third-party-notices/JDK-NOTICE','third-party-notices/ee-ci-runtime.sha256') + $assets + @(($helpers + $allRuntime) | ForEach-Object { "tools/$_" }) + @($msvcNotices | ForEach-Object { "third-party-notices/$_" }) + @($jars | ForEach-Object { "app/$_" }) + @($notices | ForEach-Object { "third-party-notices/$_" })
    Assert-PlainPath "$PSScriptRoot/runtime-files.txt"
    $expected += @(Get-Content -LiteralPath "$PSScriptRoot/runtime-files.txt" -Encoding UTF8)
    Require-SameList $expected $relative 'public image'
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $tempZip = "$work/$zipName"
    $zip = [IO.Compression.ZipFile]::Open($tempZip, 'Create')
    $digests = @{}
    try {
        foreach ($rel in $relative) {
            $entryName = "$name/$rel"; Assert-PlainPath "$image/$rel"
            $digests.Add($entryName, (Get-FileHash -LiteralPath "$image/$rel").Hash)
            $compression = if ($rel.StartsWith('app/bundles/')) { 'NoCompression' } else { 'Optimal' }
            $null = [IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, "$image/$rel", $entryName, $compression)
        }
    } finally { $zip.Dispose() }
    # Re-open the actual finished ZIP, reject missing/extra/duplicate names and re-hash every uncompressed file.
    $zip = [IO.Compression.ZipFile]::OpenRead($tempZip)
    try {
        Require-SameList @($digests.Keys) @($zip.Entries.FullName) 'ZIP'
        foreach ($entry in $zip.Entries) {
            $stream = $entry.Open()
            try { if ((Get-StreamDigest $stream) -ne $digests[$entry.FullName]) { throw "Bad ZIP entry: $($entry.FullName)" } }
            finally { $stream.Dispose() }
        }
    } finally { $zip.Dispose() }
    Assert-PlainPath $dest
    $null = [IO.Directory]::CreateDirectory((Split-Path $dest -Parent))
    [IO.File]::Move($tempZip, $dest)
    Write-Host "Checked $($digests.Count) ZIP entries. $dest"
    Get-FileHash -LiteralPath $dest -Algorithm SHA256
} finally {
    $env:JAVA_HOME = $oldJava
    Pop-Location
    Assert-PlainPath $work
    Get-PlainFiles $work | Out-Null
    Remove-Item -LiteralPath $work -Force -Recurse
}
