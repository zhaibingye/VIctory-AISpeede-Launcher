# Compile only. Requires VS C++ x64 tools and Windows 10 SDK 19041+.
[CmdletBinding()]
param([switch]$TestProfile, [string]$SevenZipHome)

$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
if (!$SevenZipHome) { $SevenZipHome = "$root/.build-tools/7zip" }
if (!(Test-Path -LiteralPath "$SevenZipHome/src/CPP/7zip/Archive/IArchive.h") -or
    (Get-FileHash -LiteralPath "$SevenZipHome/7z.dll").Hash -ne '500DB9EB17F3C21B729BA41DD02ECFE1823DA05028C7E4BA129084CC74CC364E') {
    throw 'Prepare the official x64 7-Zip 26.06 headers and DLL as described in scripts/public/BUILD.md.'
}
$out = Join-Path $root 'build/native'
$null = New-Item -Force -ItemType Directory -Path $out
$vcvars = $null
if ($env:VSCMD_ARG_TGT_ARCH -ne 'x64' -or -not (Get-Command cl.exe -ErrorAction SilentlyContinue)) {
    $vswhere = Join-Path ${env:ProgramFiles(x86)} 'Microsoft Visual Studio/Installer/vswhere.exe'
    if (-not (Test-Path -LiteralPath $vswhere)) { throw 'Install VS C++ Build Tools with a Windows 10/11 SDK or use an x64 Native Tools prompt.' }
    $vs = & $vswhere -latest -products '*' -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath
    if (-not $vs) { throw 'Cannot locate an x64 MSVC toolchain with vswhere.' }
    $vcvars = Join-Path $vs 'VC/Auxiliary/Build/vcvars64.bat'
}

# Relative ASCII paths keep command lines independent of the checkout location
# and code page. vcvars modifies only the temporary cmd.exe environment.
Push-Location -LiteralPath $out
try {
    $flags = '/nologo /std:c++17 /EHsc /W4 /O2 /MT /utf-8'
    $commands = @()
    if ($vcvars) { $commands += ('call "{0}" >nul' -f $vcvars) }
    $commands += ('cl.exe {0} /I"{1}\src" /Fe:unpack.exe ..\..\native\unpack.cpp /link /MACHINE:X64 /INCREMENTAL:NO /Brepro' -f $flags,$SevenZipHome)
    foreach ($target in @('gpu-probe', 'larp-profile', 'launch-game')) {
        $commands += "cl.exe $flags /Fe:$target.exe ..\..\native\$target.cpp /link /MACHINE:X64 /INCREMENTAL:NO /Brepro"
    }
    if ($TestProfile) {
        $commands += "cl.exe $flags /Fe:larp-profile-test.exe ..\..\native\tests\larp-profile-test.cpp /link /MACHINE:X64 /INCREMENTAL:NO /Brepro"
        $commands += '.\larp-profile-test.exe'
    }
    $jdk = $env:JAVA_HOME
    if (-not $jdk -or -not (Test-Path -LiteralPath "$jdk/include/win32/jni_md.h")) {
        $jdk = Get-ChildItem -Path "$root/.build-tools/jdk-*" -Directory -ErrorAction SilentlyContinue |
            Where-Object { Test-Path -LiteralPath "$($_.FullName)/include/win32/jni_md.h" } |
            Select-Object -First 1 -ExpandProperty FullName
    }
    if (-not $jdk) { throw 'The private-qbit JNI library needs JDK headers. Set JAVA_HOME or run prepare-jdk.ps1.' }
    $commands += ('cl.exe {0} /LD /I"{1}\include" /I"{1}\include\win32" /Fe:private-qbit.dll ..\..\native\private-qbit.cpp /link /MACHINE:X64 /INCREMENTAL:NO /Brepro' -f $flags,$jdk)
    & $env:ComSpec /d /c ($commands -join ' && ')
    if ($LASTEXITCODE -ne 0) { throw "Native helper compilation failed ($LASTEXITCODE)." }
    Copy-Item -LiteralPath "$SevenZipHome/7z.dll" -Destination "$out/7z.dll" -Force
} finally {
    Pop-Location
}
