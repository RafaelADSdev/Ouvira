param(
  [switch]$SelfContained
)
$ErrorActionPreference = 'Stop'
$root = Resolve-Path (Join-Path $PSScriptRoot '..')
$project = Join-Path $root 'Ouvira.Windows\Ouvira.Windows.csproj'
$outDir = Join-Path $root 'dist\win-x64'

if (Test-Path $outDir) {
  Remove-Item -Recurse -Force $outDir
}

$scFlag = if ($SelfContained) { 'true' } else { 'false' }
Write-Host "Empacotando Ouvira.Windows.exe (win-x64, SelfContained=$scFlag)..."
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
  throw "Executável não encontrado em $exe"
}
$hash = (Get-FileHash $exe -Algorithm SHA256).Hash
Write-Host "Pacote pronto em: $exe"
Write-Host "SHA-256: $hash"
