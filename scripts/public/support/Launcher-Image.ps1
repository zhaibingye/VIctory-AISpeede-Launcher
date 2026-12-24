# Shared jpackage inputs for the local and the isolated public build.
# Each build still verifies its own runtime inventory and third-party dependencies.
function Get-LauncherModules {
    return 'java.desktop,java.compiler,java.instrument,java.sql,java.net.http,jdk.crypto.ec,jdk.unsupported,jdk.charsets,jdk.localedata,jdk.accessibility,jdk.security.auth'
}

function Get-LauncherHelpers {
    return @('gpu-probe.exe','larp-profile.exe','launch-game.exe','private-qbit.dll','unpack.exe','7z.dll')
}

# Fixed destination names let the v2.3 updater replace the files in app/ by name.
function Get-LauncherBundles([string]$Root) {
    $dir = "$Root/build/offline-bundles"
    foreach ($catalog in 'bundles.txt','vodka-runtimes.txt') {
        if (![IO.File]::Exists("$dir/$catalog") -or
            [IO.File]::ReadAllText("$dir/$catalog") -cne [IO.File]::ReadAllText("$Root/src/main/resources/$catalog")) {
            throw "Missing or stale $catalog. Run python scripts/public/prepare-bundles.py first."
        }
    }
    return @('vodka.zip','larp-nvidia.zip','larp-amd.zip','larp-arc.zip','components.zip','MicrosoftEdgeWebView2RuntimeInstallerX64.exe')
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
        '--jlink-options', '--strip-native-commands --strip-debug --no-man-pages --no-header-files --compress=zip-6',
        '--java-options', '--enable-native-access=ALL-UNNAMED',
        '--java-options', '-Dfile.encoding=UTF-8', '--java-options', '-Djava.io.tmpdir=$APPDIR/../LauncherData/Temp'
    )
    & "$Jdk/bin/jpackage.exe" @arguments
    if ($LASTEXITCODE -ne 0) { throw "jpackage failed ($LASTEXITCODE)." }
    & "$PSScriptRoot/Launcher-Manifest.ps1" -Executable "$Destination/$Name/$Name.exe"
}
