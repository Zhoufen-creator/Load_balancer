# Start one experiment scenario in the background (EXPERIMENTS.md section 3): backends A, B, C with the scenario's
# --cpu-work-ms / --delay-ms / --max-concurrent flags, and the load balancer with config\lb-experiment.json.
# Stops any running demo/experiment processes first. Logs go to logs\.
# Usage: scripts\start-experiment.ps1 -Scenario S1|S2|S3 [-NoBuild]
param(
    [Parameter(Mandatory = $true)][ValidateSet('S1', 'S2', 'S3')][string]$Scenario,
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
foreach ($j in $jars) { if (-not (Test-Path $j)) { Write-Error "$j not found - build first"; exit 1 } }

# stop whatever is running, then wait until the ports are free
& "$root\scripts\stop-demo.ps1" *> $null
$ports = @(8080, 8081, 9001, 9002, 9003)
for ($i = 0; $i -lt 40; $i++) {
    $busy = $ports | Where-Object { Get-NetTCPConnection -LocalPort $_ -State Listen -ErrorAction SilentlyContinue }
    if (-not $busy) { break }
    Start-Sleep -Milliseconds 250
}
if ($busy) { Write-Host "Ports still in use: $($busy -join ', ')" -ForegroundColor Red; exit 1 }

# scenario table (EXPERIMENTS section 3); S3 starts like S1, the slowdown is injected by loadgen
$normal = @{ cpu = 2; delay = 20; max = 8 }
$weak = @{ cpu = 6; delay = 20; max = 4 }
$spec = @{ A = $normal; B = $normal; C = $normal }
if ($Scenario -eq 'S2') { $spec['C'] = $weak }

New-Item -ItemType Directory -Force -Path 'logs' | Out-Null

# Launch through WMI (cmd /c with redirection): the child gets no inherited handles, so a caller that pipes or
# captures this script's output is not blocked until the processes exit.
function Start-Hidden([string]$JavaArgs, [string]$LogName) {
    $cmd = "cmd.exe /c java $JavaArgs >logs\$LogName.out 2>logs\$LogName.err"
    $r = Invoke-CimMethod -ClassName Win32_Process -MethodName Create -Arguments @{ CommandLine = $cmd; CurrentDirectory = $root }
    if ($r.ReturnValue -ne 0) { throw "could not start $LogName (WMI code $($r.ReturnValue))" }
}

$ports = @{ A = 9001; B = 9002; C = 9003 }
foreach ($id in 'A', 'B', 'C') {
    $s = $spec[$id]
    Start-Hidden ("-jar backend\target\backend.jar --id $id --port $($ports[$id]) --cpu-work-ms $($s.cpu) " +
        "--delay-ms $($s.delay) --max-concurrent $($s.max)") "backend-$id"
    Write-Host "backend $id  port $($ports[$id])  cpu-work $($s.cpu)  delay $($s.delay)  max-concurrent $($s.max)"
}
Start-Sleep -Milliseconds 800
Start-Hidden '-jar balancer\target\balancer.jar --config config\lb-experiment.json' 'balancer'
Write-Host 'balancer     ports 8080 / 8081  config config\lb-experiment.json'

# wait until all three backends are UP and the LB has polled their /metrics
$ready = $false
for ($i = 0; $i -lt 120; $i++) {
    Start-Sleep -Milliseconds 250
    try {
        $snap = Invoke-RestMethod -UseBasicParsing -TimeoutSec 1 http://127.0.0.1:8081/api/snapshot
        $bs = @($snap.backends)
        if ($bs.Count -eq 3 -and -not ($bs | Where-Object { $_.status -ne 'UP' -or $null -eq $_.metrics -or $null -eq $_.metrics.ageMs })) {
            $ready = $true; break
        }
    } catch { }
}
if (-not $ready) {
    Write-Host "Scenario $Scenario did not become ready (3 backends UP with metrics). Check logs\." -ForegroundColor Red
    & "$root\scripts\stop-demo.ps1" *> $null
    exit 1
}
Write-Host "Scenario $Scenario is up. Stop with scripts\stop-demo.ps1" -ForegroundColor Green
