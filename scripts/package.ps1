<#
.SYNOPSIS
Build a portable Windows x64 app image in dist/VIctoryLauncher (not an installer).
.EXAMPLE
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\scripts\package.ps1
.NOTES
Needs curl.exe, tar.exe, 7-Zip and x64 VS C++ tools + Windows SDK 19041+.
Defaults to a pinned, private Temurin OpenJDK 17; no global JDK is required.
To use an existing redistributable x64 OpenJDK 17, pass -JdkHome <directory>.
The previous image, if present, is preserved alongside the new one under dist.
To verify the JVM inputs only, run .\gradlew.bat verifyPackageInput.
Neither preflight nor packaging launches the UI, native helpers or games.
#>
[CmdletBinding()]
param([string]$JdkHome, [string]$SevenZip, [switch]$SideBySide)

$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
$version = [IO.File]::ReadAllText("$root/src/main/resources/launcher-version.txt").Trim()
if ($version -notmatch '^(0|[1-9][0-9]{0,8})(\.(0|[1-9][0-9]{0,8})){2}$') { throw 'Invalid launcher-version.txt' }
if ($env:OS -ne 'Windows_NT' -or -not [Environment]::Is64BitProcess) {
    throw 'Run this build from 64-bit PowerShell on Windows x64.'
}
if (-not $JdkHome) { $JdkHome = & "$PSScriptRoot/prepare-jdk.ps1" }
else { Write-Warning 'Custom JDK: confirm its runtime redistribution terms before sharing the image. Use redistributable OpenJDK, not a commercial Oracle JDK by assumption.' }
$JdkHome = (Resolve-Path -LiteralPath $JdkHome).Path
if (-not (Test-Path -LiteralPath "$JdkHome/bin/jpackage.exe") -or
    -not (Select-String -LiteralPath "$JdkHome/release" -Pattern '^JAVA_VERSION="17(?:\.|")' -Quiet) -or
    -not (Select-String -LiteralPath "$JdkHome/release" -Pattern '^OS_ARCH="(?:x86_64|amd64)"' -Quiet)) {
    throw 'Packaging requires a complete Windows x64 JDK 17 with jpackage and jmods.'
}

$oldJavaHome = $env:JAVA_HOME
$name = 'VIctoryLauncher'
$stage = Join-Path $root ('build/jpackage-' + [Guid]::NewGuid().ToString('N'))
$dist = Join-Path $root 'dist'
Push-Location -LiteralPath $root
try {
    $env:JAVA_HOME = $JdkHome
    & .\gradlew.bat --console=plain verifyPackageInput
    if ($LASTEXITCODE -ne 0) { throw "Gradle build failed ($LASTEXITCODE)." }
    $inputDir = Join-Path $root 'build/package-input'
    & "$PSScriptRoot/build-native.ps1"
    & "$PSScriptRoot/prepare-qbittorrent.ps1" -SevenZip $SevenZip

    $null = New-Item -Force -ItemType Directory -Path $stage,$dist
    # Render directly from the verified launcher.jar resource; never package a stale ICO.
    $launcherIcon = Join-Path $stage 'launcher.ico'
    & "$JdkHome/bin/java.exe" '-Djava.awt.headless=true' '-Dfile.encoding=UTF-8' -cp "$inputDir/*" "$PSScriptRoot/MakeLauncherIcon.java" $launcherIcon
    if ($LASTEXITCODE -ne 0) { throw "Launcher icon generation failed ($LASTEXITCODE)." }
    # jdeps --multi-release 17 on the Compose/M3 runtime: desktop (AWT/fonts),
    # compiler, instrument, sql and unsupported; also preserve TLS and zh locale support.
    $modules = 'java.desktop,java.compiler,java.instrument,java.sql,java.net.http,jdk.crypto.ec,jdk.unsupported,jdk.charsets,jdk.localedata,jdk.accessibility,jdk.security.auth'
    $notice = Get-Content -LiteralPath "$root/NOTICE.txt" -Encoding UTF8
    $copyright = $notice | Where-Object { $_ -match '^Copyright \(C\) .+$' } | Select-Object -First 1
    if (-not $copyright) { throw 'NOTICE.txt is missing the original author copyright line.' }
    $author = $copyright.Substring('Copyright (C) '.Length).Trim()
    & "$JdkHome/bin/jpackage.exe" --type app-image --name $name --dest $stage --input $inputDir --icon $launcherIcon --app-version $version --vendor $author --copyright $copyright --main-jar launcher.jar --main-class launcher.MainKt --add-modules $modules --jlink-options '--strip-native-commands --strip-debug --no-man-pages --no-header-files --compress=2' --java-options '-Dfile.encoding=UTF-8' --java-options '-Djava.io.tmpdir=$APPDIR/../LauncherData/Temp'
    if ($LASTEXITCODE -ne 0) { throw "jpackage failed ($LASTEXITCODE)." }

    $image = Join-Path $stage $name
    $tools = New-Item -ItemType Directory -Path "$image/tools"
    # prepare-qbittorrent.ps1 stages only verified Enhanced Edition runtime files.
    Get-ChildItem -LiteralPath "$root/build/qbittorrent" | Copy-Item -Destination $tools -Recurse
    Copy-Item -LiteralPath "$root/build/native/gpu-probe.exe","$root/build/native/launch-game.exe","$root/build/native/private-qbit.dll" -Destination $tools
    Copy-Item -LiteralPath "$root/third-party-notices" -Destination $image -Recurse
    Get-ChildItem -LiteralPath $root -File | Where-Object Name -Match '^(LICENSE|NOTICE)(\..*)?$' | Copy-Item -Destination $image
    Get-ChildItem -LiteralPath $JdkHome -File | Where-Object Name -Match '^(LICENSE|NOTICE)(\..*)?$' | ForEach-Object {
        Copy-Item -LiteralPath $_.FullName -Destination "$image/third-party-notices/JDK-$($_.Name)"
    }

    # No GUI smoke run. Verify that jpackage copied every staged jar intact,
    # including all native/ICU resources and all application resources.
    foreach ($jar in Get-ChildItem -LiteralPath $inputDir -Filter *.jar -File) {
        $packed = Get-FileHash -LiteralPath "$image/app/$($jar.Name)" -Algorithm SHA256
        if ($packed.Hash -ne (Get-FileHash -LiteralPath $jar.FullName -Algorithm SHA256).Hash) {
            throw "Packaged jar differs from verified input: $($jar.Name)"
        }
    }
    $releaseLine = Select-String -LiteralPath "$image/runtime/release" -Pattern '^MODULES="([^"]+)"$'
    if (-not $releaseLine) { throw 'Missing module inventory from packaged runtime.' }
    $included = $releaseLine.Matches[0].Groups[1].Value.Split(' ')
    foreach ($module in $modules.Split(',')) {
        if ($included -cnotcontains $module) { throw "Incomplete runtime: missing $module." }
    }
    foreach ($file in @("$name.exe", 'LICENSE', 'NOTICE.txt', 'runtime/bin/awt.dll', 'runtime/bin/fontmanager.dll',
                         'runtime/bin/server/jvm.dll', 'runtime/legal/java.base/LICENSE',
                         'tools/qbittorrent.exe', 'tools/qt.conf', 'tools/translations/qtbase_zh_CN.qm',
                         'tools/gpu-probe.exe', 'tools/launch-game.exe', 'tools/private-qbit.dll')) {
        if (-not (Test-Path -LiteralPath "$image/$file" -PathType Leaf)) { throw "Incomplete image: missing $file." }
    }

    # Do not delete an older image: it may now contain a user's downloads.
    # A running portable image may own active downloads. Never move it for a side-by-side build.
    $dest = if ($SideBySide) { Join-Path $dist ("$name-" + (Get-Date -Format 'yyyyMMdd-HHmmss-fff')) } else { Join-Path $dist $name }
    if ($SideBySide -and (Test-Path -LiteralPath $dest)) { throw "Side-by-side destination already exists: $dest" }
    $backup = $null
    if (Test-Path -LiteralPath $dest) {
        $backup = Join-Path $dist ("$name.previous-" + (Get-Date -Format 'yyyyMMdd-HHmmss-fff'))
        Move-Item -LiteralPath $dest -Destination $backup
        Write-Host "Previous image preserved: $backup"
    }
    try { Move-Item -LiteralPath $image -Destination $dest }
    catch {
        if ($backup -and -not (Test-Path -LiteralPath $dest)) { Move-Item -LiteralPath $backup -Destination $dest }
        throw
    }
    Write-Host "App image ready: $dest/$name.exe (distribute the ENTIRE $name folder)."
} finally {
    if (Test-Path -LiteralPath $stage) { Remove-Item -LiteralPath $stage -Recurse -Force }
    $env:JAVA_HOME = $oldJavaHome
    Pop-Location
}
