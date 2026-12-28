# Windows x64, Node 24. Nao usa .env, URLs de banco ou uma conta real.
param(
    [Parameter(Mandatory=$true)][string]$Dependencies,
    [string]$Pglite
)
$ErrorActionPreference = 'Stop'
$root = (Resolve-Path -LiteralPath $Dependencies).Path
if (!$Pglite) {
    $Pglite = Join-Path $root 'node_modules/@electric-sql/pglite/dist/index.js'
}
$module = (Resolve-Path -LiteralPath $Pglite).Path
foreach ($file in @('node_modules/pg/package.json','node_modules/@embedded-postgres/windows-x64/native/bin/pg_ctl.exe','rest/postgrest.exe')) {
    if (!(Test-Path -LiteralPath (Join-Path $root $file) -PathType Leaf)) { throw "Dependencia ausente: $file" }
}
$previous = $env:OUVIRA_PGLITE_PATH
$oldSSL = $env:OPENSSL
Push-Location -LiteralPath (Join-Path $PSScriptRoot '../..')
try {
    foreach ($suite in @('access','sync','organizations','collection','connect','events','pilot','shares')) {
        & node.exe "backend/ouvira/$suite.test.mjs" $module
        if ($LASTEXITCODE) { throw "Falha em $suite" }
    }
    & node.exe backend/ouvira/concurrency.test.mjs $root --http
    if ($LASTEXITCODE) { throw 'Falha na integracao PostgreSQL/PostgREST' }
    $env:OUVIRA_PGLITE_PATH = $module
    if (!$env:OPENSSL -and (Test-Path -LiteralPath 'C:/Program Files/Git/usr/bin/openssl.exe')) {
        $env:OPENSSL = 'C:/Program Files/Git/usr/bin/openssl.exe'
    }
    & node.exe --test 'clients/connect/test/*.test.mjs' 'backend/budget/quota.test.mjs'
    if ($LASTEXITCODE) { throw 'Falha em Web, Connect ou limites de custo' }
} finally {
    Pop-Location
    $env:OUVIRA_PGLITE_PATH = $previous
    $env:OPENSSL = $oldSSL
}
