# Verifica os dois artefatos do mesmo piloto sem expor a chave de assinatura.
$ErrorActionPreference = 'Stop'
Set-Location -LiteralPath $PSScriptRoot
$jdk = Join-Path $env:JAVA_HOME 'bin'
$sdk = Join-Path $env:ANDROID_HOME 'build-tools\36.0.0'
$apk = 'app\build\outputs\apk\release\app-release.apk'
$aab = 'app\build\outputs\bundle\release\app-release.aab'

& .\gradlew.bat :app:testDebugUnitTest :app:lintDebug :app:assembleRelease :app:validatePilotBundle --max-workers=2
if ($LASTEXITCODE -ne 0) { throw 'Falha no build ou nos testes' }

$cert = & "$sdk\apksigner.bat" verify --verbose --print-certs $apk
if ($LASTEXITCODE -ne 0) { throw 'Assinatura do APK invalida' }
$cert | Select-String 'certificate SHA-256 digest'
& "$sdk\zipalign.exe" -c -P 16 4 $apk
if ($LASTEXITCODE -ne 0) { throw 'Alinhamento do APK invalido' }

# JBR can throw MissingFormatArgumentException while formatting a certificate in pt-BR.
# Set the locale for the two verification processes only.
$locale = @('-J-Duser.language=en', '-J-Duser.country=US')
$report = & "$jdk\jarsigner.exe" @locale -verify $aab
if ($LASTEXITCODE -ne 0 -or $report -notcontains 'jar verified.') { throw 'Assinatura do AAB invalida' }
$details = & "$jdk\keytool.exe" @locale -printcert -jarfile $aab
if ($LASTEXITCODE -ne 0) { throw 'AAB sem certificado' }
$sha = (($cert | Select-String 'certificate SHA-256 digest:' | Select-Object -First 1).Line -split ': ')[-1]
if (!$sha -or !(($details -join '').Replace(':','').ToLowerInvariant().Contains($sha.ToLowerInvariant()))) {
    throw 'Certificados diferentes'
}
Get-FileHash -Algorithm SHA256 -Path $apk,$aab | Format-List Path,Hash
