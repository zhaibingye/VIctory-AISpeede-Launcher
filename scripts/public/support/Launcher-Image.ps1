# Shared jpackage inputs for the local and the isolated public build.
# Each build still verifies its own runtime inventory and third-party dependencies.
function Get-LauncherModules {
    return 'java.desktop,java.compiler,java.instrument,java.sql,java.net.http,jdk.crypto.ec,jdk.unsupported,jdk.charsets,jdk.localedata,jdk.accessibility,jdk.security.auth'
}

function Get-LauncherHelpers {
    return @('gpu-probe.exe','larp-profile.exe','launch-game.exe','private-qbit.dll')
}

function New-LauncherImage {
    param(
        [Parameter(Mandatory)][string]$Jdk,
        [Parameter(Mandatory)][string]$Name,
        [Parameter(Mandatory)][string]$Destination,
        [Parameter(Mandatory)][string]$InputDirectory,
        [Parameter(Mandatory)][string]$Icon,
        [Parameter(Mandatory)][string]$Version,
        [Parameter(Mandatory)][string]$Notice
    )
    $copyright = Get-Content -LiteralPath $Notice -Encoding UTF8 |
        Where-Object { $_ -match '^Copyright \(C\) .+$' } | Select-Object -First 1
    if (!$copyright) { throw 'NOTICE.txt is missing the original author copyright line.' }
    $author = $copyright.Substring('Copyright (C) '.Length).Trim()
    $arguments = @(
        '--type', 'app-image', '--name', $Name, '--dest', $Destination, '--input', $InputDirectory,
        '--icon', $Icon, '--app-version', $Version, '--vendor', $author, '--copyright', $copyright,
        '--main-jar', 'launcher.jar', '--main-class', 'launcher.MainKt', '--add-modules', (Get-LauncherModules),
        '--jlink-options', '--strip-native-commands --strip-debug --no-man-pages --no-header-files --compress=2',
        '--java-options', '-Dfile.encoding=UTF-8', '--java-options', '-Djava.io.tmpdir=$APPDIR/../LauncherData/Temp'
    )
    & "$Jdk/bin/jpackage.exe" @arguments
    if ($LASTEXITCODE -ne 0) { throw "jpackage failed ($LASTEXITCODE)." }
    & "$PSScriptRoot/Launcher-Manifest.ps1" -Executable "$Destination/$Name/$Name.exe"
}
