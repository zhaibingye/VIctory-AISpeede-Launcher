# Private portable build JDK: no installer, admin rights or changes to JAVA_HOME/PATH.
# Returns the path to a pinned Windows x64 Eclipse Temurin OpenJDK.
[CmdletBinding()]
param()

$ErrorActionPreference = 'Stop'
. "$PSScriptRoot/deps-common.ps1"
$cache = Join-Path (Split-Path $PSScriptRoot -Parent) '.build-tools'
$name = 'OpenJDK17U-jdk_x64_windows_hotspot_17.0.21.1_2.zip'
# Digest published by adoptium/temurin17-binaries for this release's exact asset.
$hash = 'EAFBA0944F777ABDC74D5AAD16049C9B5A1275B6CE99E2939BA9F7F3E6F08C87'
$uri = "https://github.com/adoptium/temurin17-binaries/releases/download/jdk-17.0.21.1%2B2/$name"
$archive = Get-CheckedFile (Join-Path $cache "downloads/$name") $hash @($uri)
$jdk = Join-Path $cache 'jdk-17.0.21.1+2'
if (-not (Test-Path -LiteralPath "$jdk/.prepared-$hash")) {
    $tempDir = Join-Path $cache ([Guid]::NewGuid().ToString('N'))
    $null = New-Item -ItemType Directory -Path $tempDir
    try {
        & tar.exe -xf $archive -C $tempDir
        if ($LASTEXITCODE -ne 0) { throw 'Could not extract verified Temurin JDK.' }
        $unpacked = Join-Path $tempDir (Split-Path -Leaf $jdk)
        if (-not (Test-Path -LiteralPath "$unpacked/bin/jpackage.exe")) { throw 'Missing jpackage in JDK.' }
        if (Test-Path -LiteralPath $jdk) { Remove-Item -Recurse -Force -LiteralPath $jdk }
        Move-Item -LiteralPath $unpacked -Destination $jdk
        $null = New-Item -ItemType File -Path "$jdk/.prepared-$hash"
    } finally {
        Remove-Item -Recurse -Force -LiteralPath $tempDir
    }
}
return $jdk
