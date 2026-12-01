# Reject links at EVERY existing component, before opening a file or enumerating a directory.
# For new descendants, all existing parents must already have passed the check.
function Assert-PlainPath([string]$Path) {
    $full = [IO.Path]::GetFullPath($Path)
    $base = [IO.Path]::GetPathRoot($full)
    $parts = $full.Substring($base.Length).Split([char[]]'\/', [StringSplitOptions]::RemoveEmptyEntries)
    $current = $base
    foreach ($part in @('') + $parts) {
        if ($part) { $current = [IO.Path]::Combine($current, $part) }
        try { $attributes = [IO.File]::GetAttributes($current) }
        catch [IO.FileNotFoundException] { return }
        catch [IO.DirectoryNotFoundException] { return }
        if ($attributes -band [IO.FileAttributes]::ReparsePoint) { throw "Reparse point not allowed: $current" }
    }
}
