# Private portable build JDK: no installer, admin rights or changes to JAVA_HOME/PATH.
# Returns the path to a pinned Windows x64 Eclipse Temurin OpenJDK.
[CmdletBinding()]
param([switch]$InfoOnly)

$ErrorActionPreference = 'Stop'
. "$PSScriptRoot/deps-common.ps1"
$cache = Join-Path (Split-Path $PSScriptRoot -Parent) '.build-tools'
$name = 'OpenJDK25U-jdk_x64_windows_hotspot_25.0.5.1_2.zip'
# Published by adoptium/temurin25-binaries for the exact Windows x64 HotSpot ZIP.
$hash = '849D380AB0A64D9098E7D3A2DE28BEB73841C3B255C8284F019CCD8748C5EB5B'
$uri = "https://github.com/adoptium/temurin25-binaries/releases/download/jdk-25.0.5.1%2B2/$name"
$jdk = Join-Path $cache 'jdk-25.0.5.1+2'
# Offline packaging and checks need the same pin without installing anything.
if ($InfoOnly) {
    return [pscustomobject]@{ Archive = Join-Path $cache "downloads/$name"; Sha256 = $hash; Home = $jdk }
}
$archive = Get-CheckedFile (Join-Path $cache "downloads/$name") $hash @($uri)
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
