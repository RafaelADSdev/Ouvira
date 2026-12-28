[CmdletBinding()]
param(
    [string]$InstallRoot = (Join-Path $env:LOCALAPPDATA 'Programs\Ouvira'),
    [string]$DataRoot = (Join-Path $env:LOCALAPPDATA 'Ouvira'),
    [string]$UninstallRegistryKey = 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Uninstall\Ouvira.Windows',
    [switch]$SkipRegistry,
    [switch]$SkipRunningProcessCheck,
    [switch]$Quiet
)

$ErrorActionPreference = 'Stop'

function Get-NormalizedPath([string]$PathValue) {
    if ([string]::IsNullOrWhiteSpace($PathValue)) {
        throw "Caminho invalido ou vazio."
    }
    return [System.IO.Path]::GetFullPath($PathValue).TrimEnd('\', '/')
}

function Test-IsDriveRoot([string]$NormalizedPath) {
    return ($NormalizedPath -match '^[A-Za-z]:$') -or ($NormalizedPath -match '^\\\\[^\\]+\\[^\\]+$')
}

function Test-PathsOverlap([string]$PathA, [string]$PathB) {
    $a = $PathA.ToLowerInvariant()
    $b = $PathB.ToLowerInvariant()
    if ($a -eq $b) { return $true }
    $sep = [System.IO.Path]::DirectorySeparatorChar
    if ($a.StartsWith("$b$sep")) { return $true }
    if ($b.StartsWith("$a$sep")) { return $true }
    return $false
}

function Remove-EmptyDirectoryChain([string]$StartDir, [string]$StopAtDir) {
    $current = Get-NormalizedPath $StartDir
    $stop = Get-NormalizedPath $StopAtDir
    while ($current.Length -gt $stop.Length -and $current.StartsWith($stop, [System.StringComparison]::OrdinalIgnoreCase)) {
        if (-not (Test-Path -LiteralPath $current -PathType Container)) { break }
        $remaining = Get-ChildItem -Path $current -Force -ErrorAction SilentlyContinue
        if ($remaining) { break }
        Remove-Item -LiteralPath $current -Force
        $current = Split-Path -Path $current -Parent
    }
}

$normInstall = Get-NormalizedPath $InstallRoot
$normData = Get-NormalizedPath $DataRoot

if (Test-IsDriveRoot $normInstall) {
    throw "InstallRoot nao pode ser a raiz de uma unidade: $normInstall"
}
if (Test-PathsOverlap $normInstall $normData) {
    throw "Recusando desinstalar: InstallRoot e DataRoot coincidem ou se sobrepoem."
}
if (-not $SkipRegistry -and $UninstallRegistryKey -ne 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Uninstall\Ouvira.Windows') {
    throw "Desinstalador por usuario permite apenas chaves HKCU (recebido: $UninstallRegistryKey)."
}

$manifestPath = Join-Path $normInstall 'install-manifest.json'
if (-not (Test-Path -LiteralPath $manifestPath -PathType Leaf)) {
    throw "Manifesto install-manifest.json nao encontrado em '$normInstall'. Por seguranca, nenhum arquivo foi removido."
}

$manifest = Get-Content -LiteralPath $manifestPath -Raw -Encoding UTF8 | ConvertFrom-Json
if ([string]$manifest.product -ne 'Ouvira' -or $manifest.installRoot -ne $normInstall -or
    ((Get-Item -LiteralPath $normInstall -Force).Attributes -band [IO.FileAttributes]::ReparsePoint)) {
    throw "Manifesto nao pertence ao Ouvira em '$normInstall'. Operacao cancelada."
}

if (-not $SkipRunningProcessCheck) {
    $installPrefix = $normInstall + [System.IO.Path]::DirectorySeparatorChar
    $running = Get-Process -Name 'Ouvira.Windows' -ErrorAction SilentlyContinue | Where-Object {
        try {
            $_.Path -and ($_.Path.StartsWith($installPrefix, [System.StringComparison]::OrdinalIgnoreCase) -or $_.Path.Equals((Join-Path $normInstall 'Ouvira.Windows.exe'), [System.StringComparison]::OrdinalIgnoreCase))
        } catch {
            $false
        }
    }
    if ($running) {
        throw "O Ouvira esta em execucao em '$normInstall'. Feche o aplicativo antes de desinstalar."
    }
}

# Remove apenas atalhos registrados no manifesto.
$shortcutDirs = New-Object System.Collections.Generic.HashSet[string]([System.StringComparer]::OrdinalIgnoreCase)
if ($manifest.shortcuts) {
    foreach ($sc in $manifest.shortcuts) {
        if ([string]::IsNullOrWhiteSpace($sc)) { continue }
        $scNorm = Get-NormalizedPath ([string]$sc)
        if (([IO.Path]::GetFileName($scNorm) -in @('Ouvira.lnk','Desinstalar Ouvira.lnk')) -and (Test-Path -LiteralPath $scNorm -PathType Leaf)) {
            $link = (New-Object -ComObject WScript.Shell).CreateShortcut($scNorm)
            if ($link.WorkingDirectory -ne $normInstall) { continue }
            $scParent = Split-Path -Path $scNorm -Parent
            $shortcutDirs.Add($scParent) | Out-Null
            Remove-Item -LiteralPath $scNorm -Force
        }
    }
}

# Remove pasta do menu iniciar somente se estiver vazia e for chamada Ouvira.
foreach ($dir in $shortcutDirs) {
    $leaf = Split-Path -Path $dir -Leaf
    if ($leaf.Equals('Ouvira', [System.StringComparison]::OrdinalIgnoreCase) -and (Test-Path -LiteralPath $dir -PathType Container)) {
        $items = Get-ChildItem -Path $dir -Force -ErrorAction SilentlyContinue
        if (-not $items) {
            Remove-Item -LiteralPath $dir -Force
        }
    }
}

# Remove apenas os arquivos registrados no manifesto (preserva arquivos do usuario fora da lista).
$installPrefixCheck = $normInstall + [System.IO.Path]::DirectorySeparatorChar
if ($manifest.files) {
    foreach ($entry in $manifest.files) {
        $rel = [string]$entry.relativePath
        if ($rel -notmatch '^[a-zA-Z0-9_. -]+$') { continue }
        $target = [System.IO.Path]::GetFullPath((Join-Path $normInstall $rel))
        if (-not $target.StartsWith($installPrefixCheck, [System.StringComparison]::OrdinalIgnoreCase)) {
            continue
        }
        if (Test-PathsOverlap $target $normData) {
            continue
        }
        if (Test-Path -LiteralPath $target -PathType Leaf) {
            Remove-Item -LiteralPath $target -Force
            Remove-EmptyDirectoryChain -StartDir (Split-Path -Path $target -Parent) -StopAtDir $normInstall
        }
    }
}

# Remove o proprio manifesto.
if (Test-Path -LiteralPath $manifestPath -PathType Leaf) {
    Remove-Item -LiteralPath $manifestPath -Force
}

# Remove a pasta raiz de instalacao somente se ficou vazia.
$installParent = Split-Path -Path $normInstall -Parent
$pushed = $false
try {
    $cwd = Get-NormalizedPath (Get-Location).Path
    if ($cwd.StartsWith($normInstall, [System.StringComparison]::OrdinalIgnoreCase) -and (Test-Path -LiteralPath $installParent)) {
        Push-Location $installParent
        $pushed = $true
    }
    if (Test-Path -LiteralPath $normInstall -PathType Container) {
        $remaining = Get-ChildItem -Path $normInstall -Force -ErrorAction SilentlyContinue
        if (-not $remaining) {
            Remove-Item -LiteralPath $normInstall -Force
        } elseif (-not $Quiet) {
            Write-Host "Arquivos adicionais fora do manifesto foram preservados em: $normInstall"
        }
    }
}
finally {
    if ($pushed) { Pop-Location }
}

# Remove entrada de desinstalacao HKCU apenas se corresponder ao InstallRoot.
if (-not $SkipRegistry -and (Test-Path -LiteralPath $UninstallRegistryKey)) {
    $regItem = Get-ItemProperty -Path $UninstallRegistryKey -ErrorAction SilentlyContinue
    if ($regItem -and $regItem.InstallLocation) {
        $regLoc = Get-NormalizedPath ([string]$regItem.InstallLocation)
        if ($regLoc.Equals($normInstall, [System.StringComparison]::OrdinalIgnoreCase)) {
            Remove-Item -LiteralPath $UninstallRegistryKey -Recurse -Force
        }
    }
}

if (-not $Quiet) {
    Write-Host "Ouvira desinstalado de: $normInstall"
    Write-Host "Seus dados locais foram preservados em: $normData"
}
