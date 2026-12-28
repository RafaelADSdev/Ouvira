# Windows x64, Node 24 e SDK do .NET 10. Nao usa .env, URLs de banco ou uma conta real.
# As partes independentes rodam juntas. -SomenteBackend deixa de fora os testes de Web, Connect e custos.
param(
    [Parameter(Mandatory=$true)][string]$Dependencies,
    [string]$Pglite,
    [switch]$SomenteBackend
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
$repo = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '../..')).Path
$logs = Join-Path ([IO.Path]::GetTempPath()) ('ouvira-homologacao-' + [guid]::NewGuid())
$previous = $env:OUVIRA_PGLITE_PATH
$oldSSL = $env:OPENSSL
$clock = [Diagnostics.Stopwatch]::StartNew()
$running = @()

function Start-Part([string]$Name, [string]$Arguments) {
    $log = Join-Path $logs $Name
    $process = Start-Process node.exe -ArgumentList $Arguments -WorkingDirectory $repo -NoNewWindow -PassThru `
        -RedirectStandardOutput "$log.log" -RedirectStandardError "$log.err"
    $null = $process.Handle # Sem isto, o Windows PowerShell 5.1 perde o codigo de saida.
    [pscustomobject]@{ Name = $Name; Process = $process; Log = $log }
}

try {
    $null = New-Item -ItemType Directory -Path $logs
    $env:OUVIRA_PGLITE_PATH = $module
    if (!$env:OPENSSL -and (Test-Path -LiteralPath 'C:/Program Files/Git/usr/bin/openssl.exe')) {
        $env:OPENSSL = 'C:/Program Files/Git/usr/bin/openssl.exe'
    }
    $parts = [Collections.Generic.Queue[object]]::new()
    $parts.Enqueue(@('integracao', "backend/ouvira/concurrency.test.mjs `"$root`" --http"))
    if (!$SomenteBackend) {
        $parts.Enqueue(@('clientes', '--test "clients/connect/test/*.test.mjs" "backend/budget/quota.test.mjs"'))
    }
    foreach ($suite in @('access','sync','organizations','collection','connect','events','pilot','shares')) {
        $parts.Enqueue(@($suite, "backend/ouvira/$suite.test.mjs `"$module`""))
    }
    $failed = @()
    # No maximo quatro partes por vez, para nao disputar memoria com o resto da maquina.
    while ($parts.Count -or $running.Count) {
        while ($parts.Count -and $running.Count -lt 4) {
            $next = $parts.Dequeue()
            $running += Start-Part $next[0] $next[1]
        }
        Start-Sleep -Milliseconds 100
        foreach ($part in @($running | Where-Object { $_.Process.HasExited })) {
            $running = @($running | Where-Object { $_ -ne $part })
            $text = @(Get-Content -LiteralPath "$($part.Log).log" -Encoding UTF8)
            $count = ($text | Where-Object { $_ -match '(tests|pass|fail|skipped) \d+$' } | ForEach-Object { $_ -creplace '^[^a-z]+','' }) -join ', '
            if ($part.Process.ExitCode) {
                $failed += $part.Name
                Write-Host "FALHA $($part.Name): $count"
                $text | Write-Host
                Get-Content -LiteralPath "$($part.Log).err" -Encoding UTF8 | Write-Host
            } else { Write-Host "OK $($part.Name): $count" }
        }
    }
    if ($failed) { throw "Falha em $($failed -join ', ')" }
    Write-Host ("Homologacao local concluida em {0:n0} s" -f $clock.Elapsed.TotalSeconds)
} finally {
    # Interrompido no meio: espera as partes, que desligam o proprio PostgreSQL e apagam a pasta temporaria.
    foreach ($part in $running) { $null = $part.Process.WaitForExit(120000) }
    if (Test-Path -LiteralPath $logs) { Remove-Item -LiteralPath $logs -Recurse -Force -ErrorAction SilentlyContinue }
    $env:OUVIRA_PGLITE_PATH = $previous
    $env:OPENSSL = $oldSSL
}
