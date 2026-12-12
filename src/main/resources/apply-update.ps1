# SPDX-License-Identifier: GPL-3.0-only
# Embedded in the running launcher. Paths come from the process environment, never command text.
$ErrorActionPreference = 'Stop'
$stage = $env:VLU_STAGE
$root = [IO.Path]::GetDirectoryName($stage)
$plan = [IO.Path]::Combine($stage, '.update-files')
$backup = [IO.Path]::Combine($stage, '.previous')
$exe = [IO.Path]::Combine($root, 'VIctoryLauncher.exe')

function Assert-Plain([string]$path) {
    if ([IO.File]::GetAttributes($path) -band [IO.FileAttributes]::ReparsePoint) {
        throw ('Refusing a reparse point: ' + $path)
    }
}

function Get-Digest([string]$path) {
    $sha = [Security.Cryptography.SHA256]::Create()
    $stream = [IO.File]::OpenRead($path)
    try { return [BitConverter]::ToString($sha.ComputeHash($stream)).Replace('-', '') }
    finally { $stream.Dispose(); $sha.Dispose() }
}

function Replace-Launcher([switch]$Restart) {
    for ($p = $stage; $p; $p = [IO.Path]::GetDirectoryName($p)) { Assert-Plain $p }
    Assert-Plain $plan
    $data = [IO.File]::ReadAllBytes($plan)
    $sha = [Security.Cryptography.SHA256]::Create()
    try {
        if ([BitConverter]::ToString($sha.ComputeHash($data)).Replace('-', '') -ne $env:VLU_HASH) {
            throw 'Update manifest changed'
        }
    } finally { $sha.Dispose() }
    if ([IO.Directory]::Exists($backup)) { throw 'Backup already exists' }
    $dirs = [Collections.Generic.HashSet[string]]::new()
    $moves = [Collections.Generic.List[object]]::new()
    foreach ($line in [Text.Encoding]::UTF8.GetString($data).Split([char]10)) {
        $rel = $line.Substring(65)
        $src = [IO.Path]::Combine($stage, $rel)
        $dst = [IO.Path]::Combine($root, $rel)
        $old = [IO.Path]::Combine($backup, $rel)
        $parent = [IO.Path]::GetDirectoryName($rel)
        while ($parent) {
            if (!$dirs.Add($parent)) { break }
            Assert-Plain ([IO.Path]::Combine($stage, $parent))
            $live = [IO.Path]::Combine($root, $parent)
            if ([IO.Directory]::Exists($live)) { Assert-Plain $live }
            $parent = [IO.Path]::GetDirectoryName($parent)
        }
        Assert-Plain $src
        if ([IO.File]::Exists($dst)) { Assert-Plain $dst }
        if ((Get-Digest $src) -ne $line.Substring(0,64)) { throw ('Changed update file: ' + $rel) }
        $moves.Add(@{ src=$src; dst=$dst; old=$old; saved=$false; moved=$false })
    }
    try {
        foreach ($item in $moves) {
            [void][IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName($item.dst))
            if ([IO.File]::Exists($item.dst)) {
                [void][IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName($item.old))
                [IO.File]::Move($item.dst, $item.old)
                $item.saved = $true
            }
            [IO.File]::Move($item.src, $item.dst)
            $item.moved = $true
        }
        if ($Restart) {
            $lock.Dispose()
            [void][Diagnostics.Process]::Start($exe)
        }
    } catch {
        $failure = $_
        $moves.Reverse()
        foreach ($item in $moves) {
            try {
                if ($item.moved) { [IO.File]::Move($item.dst, $item.src) }
                if ($item.saved) { [IO.File]::Move($item.old, $item.dst) }
            } catch { Write-Output ('Restore manually: ' + $item.old + ' : ' + $_) }
        }
        throw $failure
    }
    # Only files actually moved by this transaction. Never recursively remove a directory.
    foreach ($item in $moves) {
        if ($item.saved) { try { [IO.File]::Delete($item.old) } catch { Write-Output $_ } }
    }
    foreach ($dir in ($dirs | Sort-Object Length -Descending)) {
        foreach ($base in @($stage, $backup)) {
            $path = [IO.Path]::Combine($base, $dir)
            if ([IO.Directory]::Exists($path)) { try { [IO.Directory]::Delete($path) } catch { Write-Output $_ } }
        }
    }
    try {
        [IO.File]::Delete($plan)
        if ([IO.Directory]::Exists($backup)) { [IO.Directory]::Delete($backup) }
        [IO.Directory]::Delete($stage)
    } catch { Write-Output $_ }
}

# Process handoff
try {
    $parent = Get-Process -Id ([int]$env:VLU_PARENT) -ErrorAction SilentlyContinue
    if ($parent -and !$parent.WaitForExit(120000)) { throw 'Timed out waiting for launcher exit' }
    $lock = [IO.File]::Open($env:VLU_LOCK, 'Open', 'ReadWrite', 'None')
    try { Replace-Launcher -Restart } finally { $lock.Dispose() }
} catch {
    Write-Output $_
    Add-Type -AssemblyName System.Windows.Forms
    [void][Windows.Forms.MessageBox]::Show(('启动器更新未完成，请查看 launcher-update.log。暂存位置：' + $stage + [Environment]::NewLine + $_), 'VIctory')
    exit 1
}
