# Drive the Docker demo (docker-compose.yml) from one terminal.
#   scripts\docker-demo.ps1 up                 build + start LB, backends A, B, C and the demo console, open the dashboard
#   scripts\docker-demo.ps1 status             backends as the LB sees them (status, score, share)
#   scripts\docker-demo.ps1 hit [n]            send n requests (default 9) and print which server answered
#   scripts\docker-demo.ps1 load [n] [c]       loadgen: n requests (default 2000), concurrency c (default 16), wait for result
#   scripts\docker-demo.ps1 load-bg [sec]      steady background load for sec seconds (default 60), watch the dashboard
#   scripts\docker-demo.ps1 slow B [ms]        B answers ms later (default 300)
#   scripts\docker-demo.ps1 weak C             C needs ~3x more CPU per request than A and B (DWS moves load away)
#   scripts\docker-demo.ps1 sick B             B fails its health check -> LB marks it DOWN, traffic goes to the others
#   scripts\docker-demo.ps1 kill B             hard-kill B's container (crash); 'revive B' starts it again
#   scripts\docker-demo.ps1 reset              undo slow/weak/sick on all backends, start killed ones
#   scripts\docker-demo.ps1 down               stop and remove everything
param(
    [Parameter(Position = 0)][string]$Action = 'help',
    [Parameter(Position = 1)][string]$Arg1,
    [Parameter(Position = 2)][string]$Arg2
)
$ErrorActionPreference = 'Continue'   # docker writes progress to stderr; don't treat it as an error
Set-Location (Split-Path -Parent $PSScriptRoot)

$Ports = @{ A = 9001; B = 9002; C = 9003 }

function Get-Id([string]$id) {
    if (-not $id) { throw "missing backend id (A, B or C)" }
    $id = $id.ToUpper()
    if (-not $Ports.ContainsKey($id)) { throw "unknown backend '$id' (A, B or C)" }
    return $id
}

function Invoke-BackendAdmin([string]$id, [string]$pathAndQuery) {
    $url = "http://127.0.0.1:$($Ports[$id])$pathAndQuery"
    try {
        $r = Invoke-RestMethod -Method Post -Uri $url -TimeoutSec 3
        Write-Host ("  {0} {1} -> {2}" -f $id, $pathAndQuery, ($r | ConvertTo-Json -Compress))
    } catch {
        Write-Host ("  {0} {1} -> not reachable ({2})" -f $id, $pathAndQuery, $_.Exception.Message) -ForegroundColor Yellow
    }
}

function Wait-Dashboard {
    for ($i = 0; $i -lt 120; $i++) {
        try { Invoke-RestMethod -TimeoutSec 1 http://127.0.0.1:8081/api/snapshot | Out-Null; return $true } catch { Start-Sleep -Milliseconds 500 }
    }
    return $false
}

function Show-Status {
    $s = Invoke-RestMethod -TimeoutSec 3 http://127.0.0.1:8081/api/snapshot
    Write-Host "Algorithm: $($s.algorithm)"
    $s.backends | Select-Object id, status,
        @{ n = 'share%';   e = { [math]::Round(100 * $_.share, 1) } },
        @{ n = 'requests'; e = { $_.totalRequests } },
        @{ n = 'active';   e = { $_.activeRequests } },
        @{ n = 'S';        e = { $_.score.S } },
        @{ n = 'stale';    e = { $_.score.stale -join ',' } },
        @{ n = 'cpu';      e = { $_.metrics.cpu } } | Format-Table -AutoSize
}

switch ($Action.ToLower()) {
    'up' {
        docker compose up -d --build
        if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
        if (Wait-Dashboard) {
            Write-Host ''
            Write-Host 'Demo is up.' -ForegroundColor Green
            Write-Host '  Dashboard    : http://localhost:8081   (button "Cong cu demo": load + faults)'
            Write-Host '  Demo page    : http://localhost:8080'
            Start-Process 'http://localhost:8081/?demo'
        } else {
            Write-Host 'Dashboard did not answer, see: docker compose logs lb' -ForegroundColor Red
        }
    }
    'down'   { docker compose --profile tools down --remove-orphans }
    'status' { Show-Status }
    'logs'   { docker compose logs --tail 50 $(if ($Arg1) { "backend-$($Arg1.ToLower())" } else { 'lb' }) }
    'hit' {
        $n = if ($Arg1) { [int]$Arg1 } else { 9 }
        $seen = @{}
        for ($i = 1; $i -le $n; $i++) {
            try {
                $r = Invoke-WebRequest -UseBasicParsing -TimeoutSec 10 http://localhost:8080/api/info
                $by = $r.Headers['X-Served-By']; $seen[$by] = 1 + [int]$seen[$by]
                Write-Host ("  #{0,-3} {1}  served by {2}" -f $i, $r.StatusCode, $by)
            } catch {
                Write-Host ("  #{0,-3} failed: {1}" -f $i, $_.Exception.Message) -ForegroundColor Yellow
            }
        }
        Write-Host ('  total: ' + (($seen.GetEnumerator() | Sort-Object Name | ForEach-Object { "$($_.Name)=$($_.Value)" }) -join '  '))
    }
    'load' {
        $n = if ($Arg1) { $Arg1 } else { '2000' }
        $c = if ($Arg2) { $Arg2 } else { '16' }
        docker compose run --rm loadgen http --url http://lb:8080/api/info --requests $n --concurrency $c
    }
    'load-bg' {
        # 100 req/s for the given time: enough to see shares and sparklines move, light enough for a laptop.
        $sec = if ($Arg1) { $Arg1 } else { '60' }
        docker rm -f ltm-loadgen-bg 2>$null | Out-Null
        docker compose run -d --rm --name ltm-loadgen-bg loadgen flood --url http://lb:8080/api/info --rps 100 --duration-s $sec 2>$null | Out-Null
        Write-Host "Background load for ~$sec s started (stop early: docker rm -f ltm-loadgen-bg)."
    }
    'slow' {
        $id = Get-Id $Arg1
        $ms = if ($Arg2) { $Arg2 } else { '300' }
        Invoke-BackendAdmin $id "/admin/delay?ms=$ms"
    }
    'weak' {
        # Same idea as experiment S2: every server waits 20 ms, the weak one also burns 15 ms of CPU (others 2 ms).
        $id = Get-Id $Arg1
        foreach ($b in $Ports.Keys | Sort-Object) {
            $cpu = if ($b -eq $id) { 15 } else { 2 }
            Invoke-BackendAdmin $b "/admin/cpu-work?ms=$cpu"
            Invoke-BackendAdmin $b '/admin/delay?ms=20'
        }
        Write-Host "Now compare: pick Round Robin in the dashboard's algorithm menu, run 'load'; then pick Dynamic Weighted Scoring, run 'load' again."
    }
    'sick'   { Invoke-BackendAdmin (Get-Id $Arg1) '/admin/health?state=down' }
    'heal'   { Invoke-BackendAdmin (Get-Id $Arg1) '/admin/health?state=up' }
    'kill'   { $id = Get-Id $Arg1; docker compose kill "backend-$($id.ToLower())"; Write-Host "Backend $id crashed. Bring it back: scripts\docker-demo.ps1 revive $id" }
    'revive' { $id = Get-Id $Arg1; docker compose start "backend-$($id.ToLower())" }
    'reset' {
        docker compose start backend-a backend-b backend-c 2>$null | Out-Null
        Start-Sleep -Seconds 1
        foreach ($b in $Ports.Keys | Sort-Object) {
            Invoke-BackendAdmin $b '/admin/delay?ms=0'
            Invoke-BackendAdmin $b '/admin/cpu-work?ms=0'
            Invoke-BackendAdmin $b '/admin/health?state=up'
        }
    }
    default {
        Get-Content $PSCommandPath | Select-Object -Skip 1 -First 12 | ForEach-Object { $_ -replace '^# ?', '' }
    }
}
