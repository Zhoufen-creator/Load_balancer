# Start one demo backend in the current window (Ctrl+C here = "kill the server").
# Usage: scripts\backend.ps1 B [-MaxConcurrent 8] [-DelayMs 0]
param(
    [Parameter(Mandatory = $true)][ValidatePattern('^[A-Za-z]$')][string]$Id,
    [int]$MaxConcurrent = 8,
    [int]$DelayMs = 0
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$jar = Join-Path $root 'backend\target\backend.jar'
if (-not (Test-Path $jar)) { Write-Error "backend.jar not found - build first: mvn -q package -DskipTests"; exit 1 }
$id = $Id.ToUpper()
$port = 9000 + ([int][char]$id - [int][char]'A' + 1)
$Host.UI.RawUI.WindowTitle = "Backend $id :$port"
Write-Host "Backend $id on port $port (max-concurrent $MaxConcurrent). Press Ctrl+C to stop it." -ForegroundColor Cyan
Set-Location $root
& java -jar $jar --id $id --port $port --max-concurrent $MaxConcurrent --delay-ms $DelayMs
