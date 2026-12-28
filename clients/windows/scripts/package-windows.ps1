param(
  [switch]$SelfContained,
  [switch]$IncludeInstaller
)
$ErrorActionPreference = 'Stop'
$root = Resolve-Path (Join-Path $PSScriptRoot '..')
$project = Join-Path $root 'Ouvira.Windows\Ouvira.Windows.csproj'
$outDir = Join-Path $root 'dist\win-x64'

[xml]$csproj = Get-Content -Path $project -Raw -Encoding UTF8
$version = ($csproj.Project.PropertyGroup | Where-Object { $_.Version } | Select-Object -First 1).Version
if ([string]::IsNullOrWhiteSpace($version)) {
  $version = '1.0.0'
}

if (Test-Path $outDir) {
  Remove-Item -LiteralPath $outDir -Recurse -Force
}

$scFlag = if ($SelfContained) { 'true' } else { 'false' }
$runtimeMode = if ($SelfContained) { 'self-contained' } else { 'framework-dependent' }
Write-Host "Empacotando Ouvira.Windows.exe v$version (win-x64, SelfContained=$scFlag)..."
dotnet publish $project `
  -c Release `
  -r win-x64 `
  --self-contained $scFlag `
  -p:PublishSingleFile=true `
  -p:IncludeNativeLibrariesForSelfExtract=true `
  -o $outDir

if ($LASTEXITCODE -ne 0) {
  throw "Falha ao empacotar Ouvira.Windows (exit $LASTEXITCODE)."
}

$exe = Join-Path $outDir 'Ouvira.Windows.exe'
if (-not (Test-Path $exe)) {
  throw "Executavel nao encontrado em $exe"
}
$hash = (Get-FileHash $exe -Algorithm SHA256).Hash
Write-Host "Pacote portatil pronto em: $exe"
Write-Host "SHA-256: $hash"

if ($IncludeInstaller) {
  $installerRoot = Join-Path $root "dist\installer\Ouvira-$version-win-x64-installer"
  $payloadDir = Join-Path $installerRoot 'payload'
  $zipPath = Join-Path $root "dist\Ouvira-$version-win-x64-setup.zip"

  if (Test-Path $installerRoot) {
    Remove-Item -LiteralPath $installerRoot -Recurse -Force
  }
  if (Test-Path $zipPath) {
    Remove-Item -Force $zipPath
  }

  New-Item -ItemType Directory -Path $payloadDir -Force | Out-Null
  Copy-Item -Path $exe -Destination (Join-Path $payloadDir 'Ouvira.Windows.exe') -Force

  $license = Join-Path $payloadDir 'OFL-Manrope.txt'
  Copy-Item -LiteralPath (Join-Path $root '..\..\OFL-Manrope.txt') -Destination $license
  $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
  $packageInfo = [ordered]@{
    product     = 'Ouvira'
    version     = $version
    architecture = 'win-x64'
    runtimeMode = $runtimeMode
    builtAtUtc  = [DateTimeOffset]::UtcNow.ToString('o')
  }
  [System.IO.File]::WriteAllText((Join-Path $payloadDir 'package-info.json'), ($packageInfo | ConvertTo-Json -Depth 4), $utf8NoBom)

  $checksumLines = @(
    "$hash  Ouvira.Windows.exe",
    "$((Get-FileHash -LiteralPath $license).Hash)  OFL-Manrope.txt",
    "$((Get-FileHash (Join-Path $payloadDir 'package-info.json') -Algorithm SHA256).Hash)  package-info.json"
  )
  [System.IO.File]::WriteAllText((Join-Path $payloadDir 'checksums.sha256'), (($checksumLines -join "`r`n") + "`r`n"), $utf8NoBom)

  foreach ($scriptFile in @('install-ouvira.ps1', 'uninstall-ouvira.ps1', 'Instalar-Ouvira.cmd', 'Desinstalar-Ouvira.cmd')) {
    Copy-Item -Path (Join-Path $PSScriptRoot $scriptFile) -Destination (Join-Path $installerRoot $scriptFile) -Force
  }

  $readmeText = @(
    "Ouvira Windows $version (win-x64) - Instalador por usuario",
    "",
    "Modo do runtime: $runtimeMode",
    "Como instalar (sem privilegios de administrador):",
    "  1. Extraia este ZIP para uma pasta temporaria.",
    "  2. Execute Instalar-Ouvira.cmd (ou: powershell -NoProfile -ExecutionPolicy Bypass -File .\install-ouvira.ps1).",
    "  Destino padrao: %LOCALAPPDATA%\Programs\Ouvira",
    "",
    "Como desinstalar preservando seus dados:",
    "  Use Configuracoes -> Aplicativos -> Ouvira ou execute Desinstalar-Ouvira.cmd.",
    "  Seus dados em %LOCALAPPDATA%\Ouvira permanecem intactos.",
    "",
    "Nota: este pacote e distribuido sem assinatura Authenticode."
  ) -join "`r`n"
  [System.IO.File]::WriteAllText((Join-Path $installerRoot 'LEIA-ME.txt'), ($readmeText + "`r`n"), $utf8NoBom)

  Compress-Archive -Path (Join-Path $installerRoot '*') -DestinationPath $zipPath -CompressionLevel Optimal
  $zipHash = (Get-FileHash $zipPath -Algorithm SHA256).Hash
  Write-Host "Instalador por usuario pronto em: $zipPath"
  Write-Host "SHA-256 (ZIP): $zipHash"
}
