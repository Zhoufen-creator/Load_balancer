param(
    [ValidateSet('Smoke','Full')][string]$Mode = 'Smoke',
    [switch]$Resume,
    [string]$Out = 'reports/stage2',
    [ValidateSet(3,5)][int]$Repeats = 5
)
$ErrorActionPreference = 'Stop'
Push-Location (Split-Path $PSScriptRoot)
try {
    $options = @('--mode', $Mode, '--out', $Out, '--repeats', $Repeats)
    if ($Resume) { $options += '--resume' }
    python -u scripts/benchmark.py @options
    if ($LASTEXITCODE -ne 0) { throw "Benchmark interrupted or failed. Check output before running with -Resume." }
} finally { Pop-Location }
