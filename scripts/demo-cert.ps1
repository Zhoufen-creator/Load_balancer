# Create a local server identity. Never import it into the system trust store.
$ErrorActionPreference = 'Stop'
Push-Location (Split-Path $PSScriptRoot)
try {
    if (Test-Path .tls/server.p12) {
        if (!(Test-Path .tls/password.txt) -or !(Test-Path .tls/server.pem)) {
            throw 'Incomplete .tls directory. Back it up before generating a new identity.'
        }
        Write-Output 'Using existing .tls/server.p12'
        return
    }
    $ErrorActionPreference = "Continue"
    $javaHome = ((java -XshowSettings:properties -version 2>&1 | Select-String 'java.home = ').ToString() -split ' = ')[1]
    $ErrorActionPreference = "Stop"
    $keytool = Join-Path $javaHome 'bin/keytool.exe'
    New-Item -ItemType Directory -Path .tls -Force | Out-Null
    $bytes = New-Object byte[] 32
    $rng = [Security.Cryptography.RandomNumberGenerator]::Create()
    try { $rng.GetBytes($bytes) } finally { $rng.Dispose() }
    [IO.File]::WriteAllText((Join-Path (Get-Location) '.tls/password.txt'), [Convert]::ToBase64String($bytes))
    $store = @('-alias','localhost','-keystore','.tls/server.p12','-storetype','PKCS12','-storepass:file','.tls/password.txt')
    & $keytool -genkeypair @store -keyalg RSA -keysize 2048 -validity 90 -dname 'CN=localhost' -ext 'SAN=DNS:localhost,IP:127.0.0.1,IP:::1' -ext 'EKU=serverAuth' -ext 'BC=ca:false'
    if ($LASTEXITCODE) { throw 'Generating server identity failed' }
    & $keytool -exportcert @store -rfc -file .tls/server.pem
    if ($LASTEXITCODE) { throw 'Exporting public certificate failed' }
} finally { Pop-Location }
