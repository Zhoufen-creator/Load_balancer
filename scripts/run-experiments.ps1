# Run the whole experiment suite S1 -> S2 -> S3 -> S4 (EXPERIMENTS.md sections 4 and 5), restarting the backends
# between scenarios, then `loadgen recommend` on the result folder reports\experiments\<yyyyMMdd-HHmm>\.
# Always stops every process at the end (also on error). Defaults = EXPERIMENTS section 4 (about 15 minutes).
# Options for a quick trial run: -Requests 200 -Repeats 2 -DurationS 12 -WarmupRequests 20 -PauseS 1
param(
    [int]$Requests = 3000,
    [ValidateRange(2, 100)][int]$Repeats = 3,
    [int]$DurationS = 30,
    [int]$MidrunS = 10,
    [int]$WarmupRequests = 200,
    [int]$PauseS = 5,
    [switch]$NoBuild
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

$jar = 'loadgen\target\loadgen.jar'
$url = 'http://127.0.0.1:8080/api/info'
$admin = 'ws://127.0.0.1:8081/ws/admin'
$algos = 'ROUND_ROBIN,LEAST_ACTIVE_REQUESTS,DYNAMIC_WEIGHTED_SCORING'
if ($MidrunS -ge $DurationS) { $MidrunS = [Math]::Max(1, [int][Math]::Floor($DurationS / 3)) }

function Start-Scenario([string]$Name) {
    $a = @{ Scenario = $Name }
    if ($NoBuild) { $a['NoBuild'] = $true }
    & "$root\scripts\start-experiment.ps1" @a
    if ($LASTEXITCODE -ne 0) { throw "start-experiment $Name failed" }
}
function Invoke-Loadgen([string[]]$LgArgs) {
    & java -jar $jar @LgArgs
    if ($LASTEXITCODE -ne 0) { throw "loadgen $($LgArgs[0]) failed (exit $LASTEXITCODE)" }
}
# arguments shared by every experiment command
function Common([string]$Scenario, [string]$Label, [string]$Algorithms) {
    return @('experiment', '--scenario', $Scenario, '--label', $Label, '--url', $url, '--admin', $admin,
        '--algorithms', $Algorithms, '--concurrency', '16', '--repeats', "$Repeats",
        '--warmup-requests', "$WarmupRequests", '--pause-s', "$PauseS", '--out', $out)
}

$stamp = Get-Date -Format 'yyyyMMdd-HHmm'
$out = "reports\experiments\$stamp"
New-Item -ItemType Directory -Force -Path $out | Out-Null
Write-Host "Results folder: $out" -ForegroundColor Cyan

try {
    if (-not $NoBuild -and -not (Test-Path $jar)) {
        Write-Host 'Building jars (mvn -q package -DskipTests)...' -ForegroundColor Yellow
        if (Get-Command mvn -ErrorAction SilentlyContinue) { & mvn -q package -DskipTests }
        else { & "$root\mvnw.cmd" -q package -DskipTests }
        if ($LASTEXITCODE -ne 0) { throw 'build failed' }
    }

    # S1 and S2: fixed number of requests, main label
    foreach ($s in 'S1', 'S2') {
        Write-Host "=== $s ===" -ForegroundColor Cyan
        Start-Scenario $s
        Invoke-Loadgen ((Common $s 'main' $algos) + @('--requests', "$Requests"))
    }

    # S3: fixed duration, B slows down (delay 200) MidrunS seconds into each run, restored (20) after each run
    Write-Host '=== S3 ===' -ForegroundColor Cyan
    Start-Scenario 'S3'
    Invoke-Loadgen ((Common 'S3' 'main' $algos) + @('--duration-s', "$DurationS",
        '--midrun', "${MidrunS}:http://127.0.0.1:9002/admin/delay?ms=200",
        '--after-run', 'http://127.0.0.1:9002/admin/delay?ms=20'))

    # S4: DWS sensitivity on the S2 configuration (EXPERIMENTS section 5): label, weights cpu,mem,load,latency, selection
    $variants = @(
        @('V0-baseline', '0.35,0.15,0.30,0.20', 'P2C'),
        @('V1-best', '0.35,0.15,0.30,0.20', 'BEST'),
        @('V2-no-mem', '0.41,0,0.35,0.24', 'P2C'),
        @('V3-cpu-only', '1,0,0,0', 'P2C'),
        @('V4-load-only', '0,0,1,0', 'P2C'),
        @('V5-latency-only', '0,0,0,1', 'P2C')
    )
    Write-Host '=== S4 (on S2) ===' -ForegroundColor Cyan
    Start-Scenario 'S2'
    foreach ($v in $variants) {
        Invoke-Loadgen ((Common 'S4' $v[0] 'DYNAMIC_WEIGHTED_SCORING') + @('--requests', "$Requests",
            '--weights', $v[1], '--selection', $v[2]))
    }

    Write-Host '=== recommend ===' -ForegroundColor Cyan
    Invoke-Loadgen @('recommend', '--in', $out)
    Write-Host "Done. Results in $out" -ForegroundColor Green
}
finally {
    & "$root\scripts\stop-demo.ps1" *> $null
}
