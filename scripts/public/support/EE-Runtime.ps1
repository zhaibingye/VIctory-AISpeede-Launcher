# Maintainer build functions only: never included as scripts in the app image.
# Callers provide absolute paths to a fresh private staging area. Never execute EE or an installer.
. "$PSScriptRoot/Check-Path.ps1"
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem

function Read-PublicPins($Path, $Count, $CanonicalDigest) {
    Assert-PlainPath $Path
    $lines = [IO.File]::ReadAllLines($Path)
    $sha = [Security.Cryptography.SHA256]::Create()
    try { $canonical = [BitConverter]::ToString($sha.ComputeHash([Text.Encoding]::ASCII.GetBytes(($lines -join "`n")+"`n"))).Replace('-','') } finally { $sha.Dispose() }
    if ($canonical -ne $CanonicalDigest -or $lines.Count -ne $Count) { throw "Wrong pinned inventory: $Path" }
    $pins = [ordered]@{}
    foreach ($line in $lines) {
        if ($line -cnotmatch '^([0-9a-f]{64})  ([a-zA-Z0-9_-][a-zA-Z0-9_.-]*(?:/[a-zA-Z0-9_-][a-zA-Z0-9_.-]*)*)$') { throw "Bad inventory row in $Path" }
        $pins.Add($matches[2],$matches[1])
    }
    return $pins
}
function Get-EEPins($Root) {
    Read-PublicPins "$Root/src/main/resources/ee-ci-runtime.sha256" 23 'cf10bd5b6b7800d26a90181889c234f8df37fe79f265d270c0e58b79b4a576ba'
}
function Get-CRTPins($Root) {
    Read-PublicPins "$Root/scripts/public/msvc-redist.sha256" 5 'e2662992c5d57998b4e71e45cb3827bab4b5601b26d623680409c9f69f21cf0a'
}
function Assert-PinnedFiles($Dir, $Pins) {
    foreach ($p in $Pins.Keys) {
        $path = "$Dir/$p"; Assert-PlainPath $path
        if (![IO.File]::Exists($path) -or (Get-FileHash -LiteralPath $path -Algorithm SHA256).Hash -ne $Pins[$p]) { throw "Missing or incorrect runtime file: $p" }
    }
}
function Open-PinnedInput($File,$Digest) {
    Assert-PlainPath $File
    if (![IO.File]::Exists($File)) { throw "Missing maintainer input: $File (see scripts/public/BUILD.md)" }
    $lock = [IO.File]::Open($File,'Open','Read','Read')
    try {
        if ((Get-FileHash -InputStream $lock -Algorithm SHA256).Hash -ne $Digest) { throw "Wrong archive digest: $File" }
        $lock.Position = 0
        return $lock
    } catch { $lock.Dispose(); throw }
}
function Copy-PinnedZipMembers($LockedStream, $Prefix, $Pins, $Output) {
    # Do not extract a whole ZIP, and do not derive an output path from an entry name.
    $zip = [IO.Compression.ZipArchive]::new($LockedStream,'Read',$true)
    try {
        foreach ($p in $Pins.Keys) {
            $hits = @($zip.Entries | Where-Object { $_.FullName -ieq ($Prefix+$p) })
            if ($hits.Count -ne 1 -or $hits[0].FullName -cne ($Prefix+$p) -or $hits[0].Length -le 0 -or $hits[0].Length -gt 32MB) { throw "Missing, ambiguous or oversized archive member: $Prefix$p" }
            $to = "$Output/$p"; Assert-PlainPath $to
            $null = [IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName($to))
            [IO.Compression.ZipFileExtensions]::ExtractToFile($hits[0],$to,$false)
        }
    } finally { $zip.Dispose() }
    Assert-PinnedFiles $Output $Pins
}
function Stage-PublicEE($Root, $Output, $EE, $CRT, $PortableZip, $PortableSha256, $RawArtifact, $VSIX, $SevenZip) {
    Assert-PlainPath $Output
    if ([IO.Directory]::Exists($Output)) { throw "EE staging must start empty: $Output" }
    $null = [IO.Directory]::CreateDirectory($Output)
    if ($PortableZip -or $PortableSha256) {
        if (!$PortableZip -or $PortableSha256 -notmatch '^[0-9a-fA-F]{64}$' -or $RawArtifact -or $VSIX -or $SevenZip) { throw 'Specify -PortableZip AND its trusted published -PortableSha256, without raw artifact options.' }
        $lock = Open-PinnedInput $PortableZip $PortableSha256
        try {
            Copy-PinnedZipMembers $lock 'VIctoryLauncher/tools/' $EE $Output
            $lock.Position = 0; Copy-PinnedZipMembers $lock 'VIctoryLauncher/tools/' $CRT $Output
        } finally { $lock.Dispose() }
    } else {
        $cache = "$Root/.build-tools/ee-ci"
        if (!$RawArtifact) { $RawArtifact = "$cache/ee-ci-win64-lt12.zip" }
        if (!$VSIX) { $VSIX = "$cache/vs-crt-cache/Microsoft.VC.14.52.CRT.Redist.X64.base.vsix" }
        $lock = Open-PinnedInput $RawArtifact 'c5fec8d1a3c92d57a15f5d5b8d48bc53d868b54ccf0a7754c5537d6d9c8ede2b'
        try {
            Assert-PlainPath "$cache/runtime"
            if ([IO.Directory]::Exists("$cache/runtime") -and !$SevenZip) {
                Assert-PinnedFiles "$cache/runtime" $EE
                foreach ($p in $EE.Keys) {
                    $to = "$Output/$p"; Assert-PlainPath $to
                    $null = [IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName($to))
                    [IO.File]::Copy("$cache/runtime/$p",$to,$false)
                }
            } else {
                # Raw MZ/NSIS despite workflow artifact suffix. Force NSIS handler; never launch it.
                if (!$SevenZip) { $SevenZip = "$env:ProgramFiles/7-Zip/7z.exe" }
                Assert-PlainPath $SevenZip
                $selectors = @($EE.Keys | ForEach-Object { $_.Replace('/','\') })
                & $SevenZip x -tNsis -y "-o$Output" -- $RawArtifact @selectors | Out-Host
                if ($LASTEXITCODE) { throw "EE artifact extraction failed: $LASTEXITCODE" }
            }
        } finally { $lock.Dispose() }
        Assert-PinnedFiles $Output $EE
        $lock = Open-PinnedInput $VSIX '40d09d7e3ee369b84c7fb47cb76e773c54f2614e24d72fbcbf38a3821f67f86b'
        try { Copy-PinnedZipMembers $lock 'Contents/VC/Redist/MSVC/14.52.37025/x64/Microsoft.VC145.CRT/' $CRT $Output } finally { $lock.Dispose() }
    }
}
function Assert-PublicImports($Dir,$EE,$CRT) {
    # /DEPENDENTS reads PE import and delay-load directories; it doesn't search PATH for DLLs
    # (or mistake an embedded DLL-name string for an import). Include every Qt plugin and the CRT itself.
    $vswhere = "${env:ProgramFiles(x86)}/Microsoft Visual Studio/Installer/vswhere.exe"; Assert-PlainPath $vswhere
    $dumpbin = & $vswhere -latest -products '*' -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -find 'VC\Tools\MSVC\*\bin\Hostx64\x64\dumpbin.exe' | Select-Object -Last 1
    if (!$dumpbin) { throw 'Need x64 MSVC dumpbin from VS C++ Build Tools to audit PE imports.' }; Assert-PlainPath $dumpbin
    $osDLLs = 'advapi32 authz bcrypt comdlg32 crypt32 d3d11 d3d12 d3d9 dbgeng dnsapi dwmapi dwrite dxgi gdi32 icuuc imm32 iphlpapi kernel32 mpr ncrypt netapi32 ntdll ole32 oleaut32 powrprof secur32 setupapi shell32 shlwapi uiautomationcore user32 userenv uxtheme version winhttp winmm ws2_32 wsock32 wtsapi32'.Split(' ') | ForEach-Object { "$_.dll" }
    $seen = @{}
    foreach ($p in @($EE.Keys)+@($CRT.Keys)) {
        if ($p -eq 'qt.conf') { continue }
        $pe = "$Dir/$p"
        $list = & $dumpbin /nologo /dependents $pe
        if ($LASTEXITCODE -or !($list -match '^\s+kernel32\.dll\s*$')) { throw "Cannot read imports: $p" }
        foreach ($line in $list) {
            if ($line -notmatch '^\s+([a-zA-Z0-9_.-]+\.dll)\s*$') { continue }; $dll = $matches[1].ToLowerInvariant()
            if ($CRT.Contains($dll)) { $seen[$dll] = 1 }
            elseif (!$EE.Contains($dll) -and $dll -notin $osDLLs -and $dll -notmatch '^api-ms-win-(?:core|crt|shcore)-[a-z0-9-]+\.dll$') { throw "Unresolved non-Windows dependency: $p imports $dll" }
        }
    }
    if ($seen.Count -ne $CRT.Count) { throw 'Unused/missing VC runtime in dependency closure' }
    Write-Host "PE imports checked for 22 EE/Qt images + $($seen.Count) VC Redist DLLs."
}
