# Build-time helpers. Neither the installer nor any extracted app is executed.
function Get-CheckedFile([string]$Path, [string]$Sha256, [string[]]$Urls) {
    if (Test-Path -LiteralPath $Path -PathType Leaf) {
        if ((Get-FileHash -Algorithm SHA256 -LiteralPath $Path).Hash -eq $Sha256) { return $Path }
        Write-Warning "Cached file has the wrong digest; fetching a verified replacement: $Path"
    }

    $null = New-Item -ItemType Directory -Force -Path (Split-Path $Path -Parent)
    $part = "$Path.$([Guid]::NewGuid().ToString('N')).part"
    try {
        foreach ($url in $Urls) {
            Write-Host "Fetching $url"
            & curl.exe --fail --silent --show-error --location --proto '=https' --proto-redir '=https' --connect-timeout 15 --max-time 600 --output $part $url
            if ($LASTEXITCODE -ne 0) { continue }
            if ((Get-FileHash -Algorithm SHA256 -LiteralPath $part).Hash -ne $Sha256) {
                Write-Warning "Ignoring content with unexpected SHA-256 from $url"
                continue
            }
            Move-Item -Force -LiteralPath $part -Destination $Path
            return $Path
        }
        throw "Unable to obtain verified $(Split-Path -Leaf $Path). Expected SHA-256: $Sha256"
    } finally {
        if (Test-Path -LiteralPath $part) { Remove-Item -LiteralPath $part -Force }
    }
}
