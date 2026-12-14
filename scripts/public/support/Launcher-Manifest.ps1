#Requires -Version 5.1
# SPDX-License-Identifier: GPL-3.0-only
# Run on the fresh jpackage image before signing or hashing it. JDK 17's Windows
# JLI looks up runtime\bin\java.dll through ANSI APIs before Java options apply.
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$Executable,
    [switch]$CheckOnly
)
$ErrorActionPreference = 'Stop'

function Find-ManifestTool {
    # A VS developer prompt already selects a Windows SDK. Standalone PowerShell
    # needs the SDK installation root (normally in the 32-bit registry view).
    if ($env:WindowsSdkVerBinPath) {
        $tool = Join-Path $env:WindowsSdkVerBinPath 'x64\mt.exe'
        if ([IO.File]::Exists($tool)) { return $tool }
    }
    foreach ($key in 'HKLM:\SOFTWARE\WOW6432Node\Microsoft\Windows Kits\Installed Roots',
                     'HKLM:\SOFTWARE\Microsoft\Windows Kits\Installed Roots') {
        $kits = Get-ItemPropertyValue -LiteralPath $key -Name KitsRoot10 -ErrorAction SilentlyContinue
        if (!$kits -or ![IO.Directory]::Exists("$kits\bin")) { continue }
        $versions = Get-ChildItem -LiteralPath "$kits\bin" -Directory |
            Where-Object { $_.Name -match '^10\.0\.\d+\.\d+$' } |
            Sort-Object { [version]$_.Name } -Descending
        foreach ($version in $versions) {
            $tool = Join-Path $version.FullName 'x64\mt.exe'
            if ([IO.File]::Exists($tool)) { return $tool }
        }
    }
    throw 'Missing x64 mt.exe. Install the Windows 10/11 SDK (19041 or newer).'
}

function Read-LauncherManifest {
    & $mt -nologo "-inputresource:$exe;#1" "-out:$file"
    if ($LASTEXITCODE) { throw "Cannot read launcher manifest ($LASTEXITCODE)." }
    $doc = [Xml.XmlDocument]::new()
    $doc.XmlResolver = $null
    $doc.Load($file)
    return $doc
}

$mt = Find-ManifestTool
$exe = (Get-Item -LiteralPath $Executable -ErrorAction Stop).FullName
$file = "$exe.$([guid]::NewGuid().ToString('N')).manifest"
$ns = 'http://schemas.microsoft.com/SMI/2019/WindowsSettings'
try {
    $manifest = Read-LauncherManifest
    $namespaces = [Xml.XmlNamespaceManager]::new($manifest.NameTable)
    $namespaces.AddNamespace('asm', 'urn:schemas-microsoft-com:asm.v1')
    $namespaces.AddNamespace('v3', 'urn:schemas-microsoft-com:asm.v3')
    $namespaces.AddNamespace('ws', $ns)
    $path = '/asm:assembly/v3:application/v3:windowsSettings'
    $settings = $manifest.SelectNodes($path, $namespaces)
    if ($settings.Count -ne 1) { throw 'Expected a single jpackage windowsSettings element.' }
    $existing = $manifest.SelectNodes('//*[local-name()="activeCodePage"]', $namespaces)
    if (!$CheckOnly -and $existing.Count -eq 0) {
        $node = $manifest.CreateElement('activeCodePage', $ns)
        $node.InnerText = 'UTF-8'
        [void]$settings[0].AppendChild($node)
        $manifest.Save($file)
        # Temurin's jpackage marks the freshly generated launcher read-only.
        # Change only that file, only while writing its resource, even on failure.
        $app = Get-Item -LiteralPath $exe
        $readOnly = $app.IsReadOnly
        try {
            if ($readOnly) { $app.IsReadOnly = $false }
            & $mt -nologo -manifest $file "-outputresource:$exe;#1"
            if ($LASTEXITCODE) { throw "Cannot embed UTF-8 launcher manifest ($LASTEXITCODE)." }
        } finally {
            if ($readOnly) { $app.IsReadOnly = $true }
        }
        $actual = Read-LauncherManifest
        if ($actual.DocumentElement.OuterXml -cne $manifest.DocumentElement.OuterXml) {
            throw 'Launcher manifest changed unexpectedly when embedding UTF-8.'
        }
        $manifest = $actual
    }
    $codePage = $manifest.SelectSingleNode("$path/ws:activeCodePage", $namespaces)
    if ($manifest.SelectNodes('//*[local-name()="activeCodePage"]').Count -ne 1 -or
            !$codePage -or $codePage.InnerText -cne 'UTF-8') {
        throw "Missing or conflicting UTF-8 activeCodePage in $exe"
    }
    Write-Host 'Verified UTF-8 process code page in launcher manifest.'
} finally {
    if ([IO.File]::Exists($file)) { [IO.File]::Delete($file) }
}
