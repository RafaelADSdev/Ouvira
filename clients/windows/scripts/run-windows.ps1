param(
  [ValidateSet('Debug', 'Release')]
  [string]$Configuration = 'Release'
)
$ErrorActionPreference = 'Stop'
$project = Join-Path $PSScriptRoot '..\Ouvira.Windows\Ouvira.Windows.csproj'
Write-Host "Compilando e iniciando Ouvira Windows ($Configuration)..."
dotnet run --project $project -c $Configuration
