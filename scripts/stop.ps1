# Stops what scripts\start.ps1 started, and nothing else.
$ErrorActionPreference = 'Stop'
$stateDir = if ($env:OMNILABEL_HOME) { $env:OMNILABEL_HOME } else { Join-Path $env:USERPROFILE '.omnilabel' }
$pidFile = Join-Path $stateDir 'processes.json'
if (-not (Test-Path $pidFile)) { Write-Host 'Nothing to stop'; return }

foreach ($entry in (Get-Content $pidFile -Raw | ConvertFrom-Json | ForEach-Object { $_ })) {
    $p = Get-Process -Id $entry.id -ErrorAction SilentlyContinue
    if ($p -and $p.StartTime.ToFileTimeUtc().ToString() -eq $entry.started) {
        taskkill /PID $entry.id /T /F | Out-Null
        Write-Host "Stopped $($entry.name)"
    }
}
Remove-Item $pidFile
