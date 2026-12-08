# Stop every demo process (backends + load balancer) started from this project.
$procs = Get-CimInstance Win32_Process -Filter "Name = 'java.exe' OR Name = 'javaw.exe'" |
    Where-Object { $_.CommandLine -match 'backend\.jar|balancer\.jar|loadgen\.jar' }
if (-not $procs) { Write-Host 'No demo processes running.'; exit 0 }
foreach ($p in $procs) {
    Write-Host "Stopping PID $($p.ProcessId): $($p.CommandLine)"
    Stop-Process -Id $p.ProcessId -Force -ErrorAction SilentlyContinue
}
Write-Host 'Stopped.' -ForegroundColor Green
