[CmdletBinding()]
param(
    [string]$PayloadDir,
    [string]$InstallRoot = (Join-Path $env:LOCALAPPDATA 'Programs\Ouvira'),
    [string]$DataRoot = (Join-Path $env:LOCALAPPDATA 'Ouvira'),
    [string]$DesktopShortcutDir = ([Environment]::GetFolderPath('Desktop')),
    [string]$StartMenuShortcutDir = (Join-Path ([Environment]::GetFolderPath('Programs')) 'Ouvira'),
    [string]$UninstallRegistryKey = 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Uninstall\Ouvira.Windows',
    [string]$Version,
    [ValidateSet('', 'framework-dependent', 'self-contained')]
    [string]$RuntimeMode = '',
    [switch]$NoDesktopShortcut,
    [switch]$NoStartMenuShortcut,
    [switch]$SkipShortcuts,
    [switch]$SkipRegistry,
    [switch]$SkipRuntimeCheck,
    [switch]$SkipRunningProcessCheck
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

function Test-DotNetDesktop10Available {
    try {
        $dotnetCmd = Get-Command dotnet -ErrorAction SilentlyContinue
        if ($dotnetCmd) {
            $runtimes = & $dotnetCmd.Source --list-runtimes 2>$null
            if ($runtimes -match '^Microsoft\.WindowsDesktop\.App\s+10\.') {
                return $true
            }
        }
    } catch {
        # Continua para verificacao direta em disco.
    }

    $candidates = @(
        (Join-Path $env:ProgramFiles 'dotnet\shared\Microsoft.WindowsDesktop.App'),
        (Join-Path $env:LOCALAPPDATA 'Microsoft\dotnet\shared\Microsoft.WindowsDesktop.App')
    )
    if (-not [string]::IsNullOrWhiteSpace($env:DOTNET_ROOT)) {
        $candidates += (Join-Path $env:DOTNET_ROOT 'shared\Microsoft.WindowsDesktop.App')
    }

    foreach ($dir in $candidates) {
        if (Test-Path -LiteralPath $dir) {
            $match = Get-ChildItem -Path $dir -Directory -Filter '10.*' -ErrorAction SilentlyContinue
            if ($match) { return $true }
        }
    }
    return $false
}

function Get-RelativeFilePath([string]$BaseDir, [string]$FullPath) {
    $baseNorm = (Get-NormalizedPath $BaseDir) + [System.IO.Path]::DirectorySeparatorChar
    $fullNorm = [System.IO.Path]::GetFullPath($FullPath)
    if ($fullNorm.StartsWith($baseNorm, [System.StringComparison]::OrdinalIgnoreCase)) {
        return $fullNorm.Substring($baseNorm.Length)
    }
    return [System.IO.Path]::GetFileName($fullNorm)
}

function Assert-Checksums([string]$RootDir, [string]$ChecksumFile) {
    if (-not (Test-Path -LiteralPath $ChecksumFile -PathType Leaf)) { throw "Falta checksums.sha256." }
    $checked = @{}
    $lines = Get-Content -LiteralPath $ChecksumFile -Encoding UTF8
    foreach ($rawLine in $lines) {
        $line = $rawLine.Trim()
        if ([string]::IsNullOrWhiteSpace($line) -or $line.StartsWith('#')) { continue }
        if ($line -notmatch '^([0-9A-Fa-f]{64})\s+[* ]?(.+)$') {
            throw "Linha invalida em checksums.sha256: $line"
        }
        $expectedHash = $matches[1].ToUpperInvariant()
        $relPath = $matches[2].Trim()
        if ($relPath -notmatch '^[a-zA-Z0-9_. -]+$' -or $checked.ContainsKey($relPath)) { throw 'Nome invalido ou duplicado no pacote.' }
        $checked[$relPath] = $true
        $target = Join-Path $RootDir $relPath
        if (-not (Test-Path -LiteralPath $target -PathType Leaf)) {
            throw "Arquivo ausente para verificacao SHA-256: $relPath"
        }
        $actualHash = (Get-FileHash -LiteralPath $target -Algorithm SHA256).Hash.ToUpperInvariant()
        if ($actualHash -ne $expectedHash) {
            throw "Falha de integridade SHA-256 em '$relPath' (esperado $expectedHash, obtido $actualHash)."
        }
    }
    if (!$checked['Ouvira.Windows.exe'] -or !$checked['package-info.json']) { throw 'Lista de hashes incompleta.' }
    if ($RootDir -eq $normPayload) {
        foreach ($part in Get-ChildItem -LiteralPath $RootDir -Force) {
            if ($part.PSIsContainer -or ($part.Attributes -band [IO.FileAttributes]::ReparsePoint) -or
                ($part.Name -ne 'checksums.sha256' -and !$checked[$part.Name])) { throw 'Conteudo inesperado no pacote.' }
        }
    }
}

function New-Shortcut([string]$ShortcutPath, [string]$TargetPath, [string]$WorkingDir, [string]$Arguments, [string]$Description, [string]$IconPath) {
    $parent = Split-Path -Path $ShortcutPath -Parent
    if (-not (Test-Path -LiteralPath $parent)) {
        New-Item -ItemType Directory -Path $parent -Force | Out-Null
    }
    $shell = New-Object -ComObject WScript.Shell
    $shortcut = $shell.CreateShortcut($ShortcutPath)
    $shortcut.TargetPath = $TargetPath
    $shortcut.WorkingDirectory = $WorkingDir
    if (-not [string]::IsNullOrWhiteSpace($Arguments)) {
        $shortcut.Arguments = $Arguments
    }
    $shortcut.Description = $Description
    if (-not [string]::IsNullOrWhiteSpace($IconPath) -and (Test-Path -LiteralPath $IconPath)) {
        $shortcut.IconLocation = "$IconPath,0"
    }
    $shortcut.Save()
}

# Resolve pasta de payload padrao.
if ([string]::IsNullOrWhiteSpace($PayloadDir)) {
    $defaultPayload = Join-Path $PSScriptRoot 'payload'
    $PayloadDir = if (Test-Path -LiteralPath $defaultPayload) { $defaultPayload } else { $PSScriptRoot }
}

$normPayload = Get-NormalizedPath $PayloadDir
$normInstall = Get-NormalizedPath $InstallRoot
$normData = Get-NormalizedPath $DataRoot

if (-not (Test-Path -LiteralPath $normPayload -PathType Container)) {
    throw "Pasta de payload nao encontrada: $normPayload"
}
if (Test-IsDriveRoot $normInstall) {
    throw "InstallRoot nao pode ser a raiz de uma unidade: $normInstall"
}
if (Test-IsDriveRoot $normData) {
    throw "DataRoot nao pode ser a raiz de uma unidade: $normData"
}
if (Test-PathsOverlap $normInstall $normData) {
    throw "InstallRoot e DataRoot nao podem coincidir nem se conter (InstallRoot='$normInstall', DataRoot='$normData')."
}
if (-not $SkipRegistry -and $UninstallRegistryKey -ne 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Uninstall\Ouvira.Windows') {
    throw "Instalador por usuario permite apenas chaves HKCU (recebido: $UninstallRegistryKey)."
}

# Carrega metadados opcionais do pacote.
$packageInfoPath = Join-Path $normPayload 'package-info.json'
$packageInfo = $null
if (Test-Path -LiteralPath $packageInfoPath -PathType Leaf) {
    $packageInfo = Get-Content -LiteralPath $packageInfoPath -Raw -Encoding UTF8 | ConvertFrom-Json
}
if ([string]::IsNullOrWhiteSpace($Version)) {
    $Version = if ($packageInfo -and $packageInfo.version) { [string]$packageInfo.version } else { '1.0.0' }
}
if ([string]::IsNullOrWhiteSpace($RuntimeMode)) {
    $RuntimeMode = if ($packageInfo -and $packageInfo.runtimeMode) { [string]$packageInfo.runtimeMode } else { 'framework-dependent' }
}

$sourceExe = Join-Path $normPayload 'Ouvira.Windows.exe'
if (-not (Test-Path -LiteralPath $sourceExe -PathType Leaf)) {
    throw "Executavel Ouvira.Windows.exe nao encontrado no payload: $sourceExe"
}

if (-not $SkipRuntimeCheck -and $RuntimeMode -eq 'framework-dependent') {
    if (-not (Test-DotNetDesktop10Available)) {
        throw "O .NET Desktop Runtime 10 (x64) nao foi detectado neste Windows. Instale o .NET Desktop Runtime 10 manualmente ou use o pacote self-contained. Nenhum download automatico foi iniciado."
    }
}

# Verifica se existe instancia em execucao no destino.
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
        throw "O Ouvira esta em execucao em '$normInstall'. Feche o aplicativo antes de atualizar ou instalar."
    }
}

# Valida checksums do payload antes de iniciar staging.
$checksumFile = Join-Path $normPayload 'checksums.sha256'
Assert-Checksums -RootDir $normPayload -ChecksumFile $checksumFile

# Le manifesto anterior (para upgrade seguro).
$previousManifest = $null
$previousVersion = $null
$existingManifestPath = Join-Path $normInstall 'install-manifest.json'
if (Test-Path -LiteralPath $existingManifestPath -PathType Leaf) {
    try {
        $previousManifest = Get-Content -LiteralPath $existingManifestPath -Raw -Encoding UTF8 | ConvertFrom-Json
        $previousVersion = [string]$previousManifest.version
    } catch {
        $previousManifest = $null
    }
}

if (Test-PathsOverlap $normInstall $normPayload) { throw 'Extraia o instalador fora do destino.' }
$extras = @()
if (Test-Path -LiteralPath $normInstall) {
    $folder = Get-Item -LiteralPath $normInstall -Force
    if (!$folder.PSIsContainer -or ($folder.Attributes -band [IO.FileAttributes]::ReparsePoint)) { throw 'Destino invalido.' }
    $oldFiles = @(Get-ChildItem -LiteralPath $normInstall -Force)
    if ($oldFiles.Count -gt 0) {
        if (!$previousManifest -or $previousManifest.product -ne 'Ouvira' -or
            $previousManifest.installRoot -ne $normInstall -or !$previousManifest.files) {
            throw 'A pasta existente nao e uma instalacao reconhecida. Escolha uma pasta vazia.'
        }
        foreach ($entry in $oldFiles) {
            if ($entry.PSIsContainer -or ($entry.Attributes -band [IO.FileAttributes]::ReparsePoint)) {
                throw 'Pasta ou link adicional no destino. Mova para um local seguro antes de atualizar.'
            }
            if ($entry.Name -ne 'install-manifest.json' -and $entry.Name -notin $previousManifest.files.relativePath) {
                $extras += $entry
            }
        }
    }
}

$installParent = Split-Path -Path $normInstall -Parent
if (-not (Test-Path -LiteralPath $installParent)) {
    New-Item -ItemType Directory -Path $installParent -Force | Out-Null
}

$opId = [Guid]::NewGuid().ToString('N').Substring(0, 10)
$leafName = Split-Path -Path $normInstall -Leaf
$stagingDir = Join-Path $installParent "$leafName.staging-$opId"
$backupDir = Join-Path $installParent "$leafName.backup-$opId"
$swapped = $false
$hadExisting = $false

try {
    New-Item -ItemType Directory -Path $stagingDir -Force | Out-Null

    # Copia todos os arquivos do payload para staging e valida SHA-256 individualmente.
    $payloadFiles = Get-ChildItem -Path $normPayload -File -Recurse
    $fileRecords = New-Object System.Collections.Generic.List[object]

    foreach ($file in $payloadFiles) {
        $rel = Get-RelativeFilePath -BaseDir $normPayload -FullPath $file.FullName
        $dest = Join-Path $stagingDir $rel
        $destDir = Split-Path -Path $dest -Parent
        if (-not (Test-Path -LiteralPath $destDir)) {
            New-Item -ItemType Directory -Path $destDir -Force | Out-Null
        }
        Copy-Item -LiteralPath $file.FullName -Destination $dest -Force
        $srcHash = (Get-FileHash -LiteralPath $file.FullName -Algorithm SHA256).Hash.ToUpperInvariant()
        $dstHash = (Get-FileHash -LiteralPath $dest -Algorithm SHA256).Hash.ToUpperInvariant()
        if ($srcHash -ne $dstHash) {
            throw "Falha ao verificar copia em staging para '$rel'."
        }
        $fileRecords.Add([ordered]@{
            relativePath = $rel
            sizeBytes    = [long]$file.Length
            sha256       = $dstHash
        })
    }

    # Inclui scripts locais de desinstalacao dentro da pasta instalada.
    foreach ($helperName in @('uninstall-ouvira.ps1', 'Desinstalar-Ouvira.cmd')) {
        $helperSrc = Join-Path $PSScriptRoot $helperName
        $helperDest = Join-Path $stagingDir $helperName
        if ((Test-Path -LiteralPath $helperSrc -PathType Leaf) -and -not (Test-Path -LiteralPath $helperDest -PathType Leaf)) {
            Copy-Item -LiteralPath $helperSrc -Destination $helperDest -Force
            $helperInfo = Get-Item -Path $helperDest
            $helperHash = (Get-FileHash -LiteralPath $helperDest -Algorithm SHA256).Hash.ToUpperInvariant()
            $fileRecords.Add([ordered]@{
                relativePath = $helperName
                sizeBytes    = [long]$helperInfo.Length
                sha256       = $helperHash
            })
        }
    }

    # Revalida checksums dentro do staging antes da troca.
    Assert-Checksums -RootDir $stagingDir -ChecksumFile (Join-Path $stagingDir 'checksums.sha256')

    # Troca segura com backup para rollback.
    if (Test-Path -LiteralPath $normInstall) {
        foreach ($extra in $extras) {
            $dest = Join-Path $stagingDir $extra.Name
            [IO.File]::Copy($extra.FullName, $dest, $false)
        }
        Move-Item -LiteralPath $normInstall -Destination $backupDir
        $hadExisting = $true
    }
    Move-Item -LiteralPath $stagingDir -Destination $normInstall
    $swapped = $true

    $installedExe = Join-Path $normInstall 'Ouvira.Windows.exe'
    $installedUninstaller = Join-Path $normInstall 'uninstall-ouvira.ps1'

    # Cria atalhos por usuario (sem elevacao).
    $createdShortcuts = New-Object System.Collections.Generic.List[string]
    if (-not $SkipShortcuts) {
        if (-not $NoStartMenuShortcut -and -not [string]::IsNullOrWhiteSpace($StartMenuShortcutDir)) {
            $normStartMenu = Get-NormalizedPath $StartMenuShortcutDir
            $smShortcut = Join-Path $normStartMenu 'Ouvira.lnk'
            New-Shortcut -ShortcutPath $smShortcut -TargetPath $installedExe -WorkingDir $normInstall -Arguments '' -Description "Ouvira Windows $Version" -IconPath $installedExe
            $createdShortcuts.Add($smShortcut)

            if (Test-Path -LiteralPath $installedUninstaller -PathType Leaf) {
                $smUninstall = Join-Path $normStartMenu 'Desinstalar Ouvira.lnk'
                $uninstallArgs = "-NoProfile -ExecutionPolicy Bypass -File `"$installedUninstaller`" -InstallRoot `"$normInstall`" -DataRoot `"$normData`""
                New-Shortcut -ShortcutPath $smUninstall -TargetPath (Join-Path $env:SystemRoot 'System32\WindowsPowerShell\v1.0\powershell.exe') -WorkingDir $normInstall -Arguments $uninstallArgs -Description 'Desinstalar Ouvira (preserva seus dados locais)' -IconPath $installedExe
                $createdShortcuts.Add($smUninstall)
            }
        }
        if (-not $NoDesktopShortcut -and -not [string]::IsNullOrWhiteSpace($DesktopShortcutDir)) {
            $normDesktop = Get-NormalizedPath $DesktopShortcutDir
            $deskShortcut = Join-Path $normDesktop 'Ouvira.lnk'
            New-Shortcut -ShortcutPath $deskShortcut -TargetPath $installedExe -WorkingDir $normInstall -Arguments '' -Description "Ouvira Windows $Version" -IconPath $installedExe
            $createdShortcuts.Add($deskShortcut)
        }
    }

    # Grava manifesto auditavel da instalacao.
    [long]$totalBytes = 0
    foreach ($rec in $fileRecords) {
        $totalBytes += [long]$rec.sizeBytes
    }
    $manifestUninstallScript = $null
    if (Test-Path -LiteralPath $installedUninstaller -PathType Leaf) {
        $manifestUninstallScript = $installedUninstaller
    }
    $manifest = [ordered]@{
        schemaVersion    = 1
        product          = 'Ouvira'
        version          = $Version
        previousVersion  = $previousVersion
        runtimeMode      = $RuntimeMode
        architecture     = 'win-x64'
        perUser          = $true
        installedAtUtc   = [DateTimeOffset]::UtcNow.ToString('o')
        installRoot      = $normInstall
        dataRoot         = $normData
        executable       = $installedExe
        uninstallScript  = $manifestUninstallScript
        totalSizeBytes   = [long]$totalBytes
        shortcuts        = $createdShortcuts.ToArray()
        files            = $fileRecords.ToArray()
    }
    $manifestPath = Join-Path $normInstall 'install-manifest.json'
    $manifestJson = $manifest | ConvertTo-Json -Depth 6
    $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
    [System.IO.File]::WriteAllText($manifestPath, $manifestJson, $utf8NoBom)

    # Registro de desinstalacao por usuario (HKCU, sem elevacao).
    if (-not $SkipRegistry) {
        if (-not (Test-Path -LiteralPath $UninstallRegistryKey)) {
            New-Item -Path $UninstallRegistryKey -Force | Out-Null
        }
        $estimatedKb = [int][Math]::Max(1, [Math]::Ceiling($totalBytes / 1024.0))
        $uninstallCmd = "powershell.exe -NoProfile -ExecutionPolicy Bypass -File `"$installedUninstaller`" -InstallRoot `"$normInstall`" -DataRoot `"$normData`""
        Set-ItemProperty -Path $UninstallRegistryKey -Name 'DisplayName' -Value 'Ouvira' -Type String
        Set-ItemProperty -Path $UninstallRegistryKey -Name 'DisplayVersion' -Value $Version -Type String
        Set-ItemProperty -Path $UninstallRegistryKey -Name 'Publisher' -Value 'Ouvira' -Type String
        Set-ItemProperty -Path $UninstallRegistryKey -Name 'InstallLocation' -Value $normInstall -Type String
        Set-ItemProperty -Path $UninstallRegistryKey -Name 'DisplayIcon' -Value $installedExe -Type String
        Set-ItemProperty -Path $UninstallRegistryKey -Name 'UninstallString' -Value $uninstallCmd -Type String
        Set-ItemProperty -Path $UninstallRegistryKey -Name 'QuietUninstallString' -Value "$uninstallCmd -Quiet" -Type String
        Set-ItemProperty -Path $UninstallRegistryKey -Name 'Comments' -Value "Instalacao por usuario. Dados locais em $normData sao preservados ao desinstalar." -Type String
        Set-ItemProperty -Path $UninstallRegistryKey -Name 'NoModify' -Value 1 -Type DWord
        Set-ItemProperty -Path $UninstallRegistryKey -Name 'NoRepair' -Value 1 -Type DWord
        Set-ItemProperty -Path $UninstallRegistryKey -Name 'EstimatedSize' -Value $estimatedKb -Type DWord
        Set-ItemProperty -Path $UninstallRegistryKey -Name 'InstallDate' -Value ([DateTime]::UtcNow.ToString('yyyyMMdd')) -Type String
    }

    # Remove atalhos antigos que nao pertencem mais ao conjunto atual.
    if ($previousManifest -and $previousManifest.shortcuts) {
        foreach ($oldShortcut in $previousManifest.shortcuts) {
            if ([string]::IsNullOrWhiteSpace($oldShortcut)) { continue }
            $stillUsed = $createdShortcuts | Where-Object { $_.Equals($oldShortcut, [System.StringComparison]::OrdinalIgnoreCase) }
            if (-not $stillUsed -and ([IO.Path]::GetFileName($oldShortcut) -in @('Ouvira.lnk','Desinstalar Ouvira.lnk')) -and (Test-Path -LiteralPath $oldShortcut -PathType Leaf)) {
                $link = (New-Object -ComObject WScript.Shell).CreateShortcut($oldShortcut)
                if ($link.WorkingDirectory -ne $normInstall) { continue }
                Remove-Item -LiteralPath $oldShortcut -Force -ErrorAction SilentlyContinue
            }
        }
    }

    # Somente apos tudo concluir com sucesso, remove o backup da versao anterior.
    if ($hadExisting -and (Test-Path -LiteralPath $backupDir)) {
        try { Remove-Item -LiteralPath $backupDir -Recurse -Force }
        catch { Write-Warning "Atualizado. A copia anterior permanece em $backupDir." }
    }

    $action = if ($previousVersion) { "Atualizado de $previousVersion para $Version" } else { "Instalado ($Version)" }
    Write-Host "Ouvira $action com sucesso em: $normInstall"
    Write-Host "Dados locais preservados em: $normData"
}
catch {
    if ($swapped) {
        if (Test-Path -LiteralPath $normInstall) {
            Remove-Item -LiteralPath $normInstall -Recurse -Force -ErrorAction SilentlyContinue
        }
    }
    if ($hadExisting -and (Test-Path -LiteralPath $backupDir) -and !(Test-Path -LiteralPath $normInstall)) {
            Move-Item -LiteralPath $backupDir -Destination $normInstall
            Write-Warning "Instalacao revertida com seguranca para a versao anterior em: $normInstall"
    }
    if (Test-Path -LiteralPath $stagingDir) {
        Remove-Item -LiteralPath $stagingDir -Recurse -Force -ErrorAction SilentlyContinue
    }
    throw
}
