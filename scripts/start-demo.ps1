# Start backends A, B, C (ports 9001-9003, --max-concurrent 8) and the load balancer (config/lb-demo.json),
# each in its own window. Usage: scripts\start-demo.ps1 [-Config config\lb-demo.json] [-NoBuild]
param(
    [string]$Config = 'config\lb-demo.json',
    [switch]$NoBuild
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

$jars = @('backend\target\backend.jar', 'balancer\target\balancer.jar', 'loadgen\target\loadgen.jar')
$missing = $jars | Where-Object { -not (Test-Path $_) }
if ($missing -and -not $NoBuild) {
    Write-Host 'Building jars (mvn -q package -DskipTests)...' -ForegroundColor Yellow
    if (Get-Command mvn -ErrorAction SilentlyContinue) { & mvn -q package -DskipTests }
    else { & "$root\mvnw.cmd" -q package -DskipTests }
    if ($LASTEXITCODE -ne 0) { Write-Error 'build failed'; exit 1 }
}

# refuse to start twice
$busy = @(8080, 8081, 9001, 9002, 9003) | Where-Object {
    Get-NetTCPConnection -LocalPort $_ -State Listen -ErrorAction SilentlyContinue
}
if ($busy) { Write-Host "Ports already in use: $($busy -join ', '). Run scripts\stop-demo.ps1 first." -ForegroundColor Red; exit 1 }

$shell = (Get-Process -Id $PID).Path
foreach ($id in 'A', 'B', 'C') {
    Start-Process -FilePath $shell -WorkingDirectory $root -ArgumentList @(
        '-NoExit', '-ExecutionPolicy', 'Bypass', '-File', "$root\scripts\backend.ps1", $id)
}
Start-Sleep -Milliseconds 800
$lbCmd = "`$Host.UI.RawUI.WindowTitle = 'Load balancer :8080 / dashboard :8081'; java -jar balancer\target\balancer.jar --config '$($Config -replace "'","''")'"
Start-Process -FilePath $shell -WorkingDirectory $root -ArgumentList @('-NoExit', '-ExecutionPolicy', 'Bypass', '-Command', $lbCmd)

# wait for the dashboard
$ok = $false
for ($i = 0; $i -lt 40; $i++) {
    Start-Sleep -Milliseconds 250
    try { Invoke-WebRequest -UseBasicParsing -TimeoutSec 1 http://127.0.0.1:8081/api/snapshot | Out-Null; $ok = $true; break } catch { }
}
$lan = (Get-NetIPAddress -AddressFamily IPv4 -ErrorAction SilentlyContinue |
        Where-Object { $_.IPAddress -notlike '127.*' -and $_.IPAddress -notlike '169.254.*' -and $_.PrefixOrigin -ne 'WellKnown' } |
        Select-Object -First 1 -ExpandProperty IPAddress)
Write-Host ''
if ($ok) { Write-Host 'Demo is up.' -ForegroundColor Green } else { Write-Host 'LB did not answer yet - check its window.' -ForegroundColor Yellow }
Write-Host "  Dashboard : http://127.0.0.1:8081"
Write-Host "  Demo page : http://127.0.0.1:8080/   (LAN: http://${lan}:8080/)"
Write-Host "  Loadgen   : java -jar loadgen\target\loadgen.jar http --url http://127.0.0.1:8080/api/info --requests 300 --concurrency 20"
Write-Host "  Restart a killed backend: scripts\backend.ps1 B"
Write-Host "  Stop everything: scripts\stop-demo.ps1"
