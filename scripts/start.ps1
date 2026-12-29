# Starts OmniLabel's ML service and backend in the background. Safe to run twice: anything already
# running is left alone. Logs and process IDs go to %USERPROFILE%\.omnilabel.
#
#   scripts\start.ps1          background services only (what the Windows startup shortcut runs)
#   scripts\start.ps1 -Open    also start the web page and open it
param([switch]$Open)
$ErrorActionPreference = 'Stop'

$root = Split-Path $PSScriptRoot
$stateDir = if ($env:OMNILABEL_HOME) { $env:OMNILABEL_HOME } else { Join-Path $env:USERPROFILE '.omnilabel' }
$logs = Join-Path $stateDir 'logs'
$pidFile = Join-Path $stateDir 'processes.json'
New-Item -ItemType Directory -Force $logs, (Join-Path $stateDir 'app') | Out-Null

function Test-Port([int]$Port) {
    [bool](Get-NetTCPConnection -State Listen -LocalPort $Port -ErrorAction SilentlyContinue)
}

function Start-Hidden([string]$Name, [string]$File, [string[]]$Arguments, [string]$Dir) {
    $p = Start-Process $File $Arguments -WorkingDirectory $Dir -WindowStyle Hidden -PassThru `
        -RedirectStandardOutput (Join-Path $logs "$Name.log") -RedirectStandardError (Join-Path $logs "$Name.err.log")
    # The start time guards against stopping an unrelated process that later reuses the ID
    $script:started += [pscustomobject]@{ name = $Name; id = $p.Id; started = $p.StartTime.ToFileTimeUtc().ToString() }
    Write-Host "Started $Name"
}

$started = @()
try {
    if (Test-Port 8000) {
        Write-Host 'Port 8000 is in use, so the ML service was not started'
    } else {
        # Use the downloaded model as is, so starting up does not need the internet
        $cache = if ($env:HF_HOME) { $env:HF_HOME } else { Join-Path $env:USERPROFILE '.cache\huggingface' }
        if (Test-Path (Join-Path $cache 'hub\models--sentence-transformers--all-MiniLM-L6-v2\snapshots')) { $env:HF_HUB_OFFLINE = '1' }
        Start-Hidden 'ml-service' (Join-Path $root 'ml-service\.venv\Scripts\python.exe') `
            @('-m', 'uvicorn', 'app:app', '--host', '127.0.0.1', '--port', '8000') (Join-Path $root 'ml-service')
    }

    if (Test-Port 8080) {
        Write-Host 'Port 8080 is in use, so the backend was not started'
    } else {
        $backend = Join-Path $root 'backend'
        $built = Get-ChildItem (Join-Path $backend 'target\backend-*.jar') -ErrorAction SilentlyContinue | Select-Object -First 1
        $newest = Get-ChildItem (Join-Path $backend 'src\main'), (Join-Path $backend 'pom.xml') -Recurse -File |
            Sort-Object LastWriteTime -Descending | Select-Object -First 1
        if (-not $built -or $newest.LastWriteTime -gt $built.LastWriteTime) {
            Write-Host 'Building the backend...'
            Push-Location $backend
            try { cmd /c "`"$backend\mvnw.cmd`" -q -DskipTests package > `"$logs\build.log`" 2>&1" } finally { Pop-Location }
            if ($LASTEXITCODE -ne 0) { Write-Host "Build failed, see $logs\build.log" }
            $built = Get-ChildItem (Join-Path $backend 'target\backend-*.jar') -ErrorAction SilentlyContinue | Select-Object -First 1
        }
        if (-not $built) { throw 'There is no backend build to run' }
        # Run a copy, because Windows locks a running jar and that would break the next build
        $jar = Join-Path $stateDir 'app\omnilabel.jar'
        Copy-Item $built.FullName $jar -Force
        $java = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin\java.exe' } else { 'java' }
        Start-Hidden 'backend' $java @('-Xmx512m', '-jar', "`"$jar`"") $backend
    }

    if ($Open) {
        if (-not (Test-Port 5173)) {
            Start-Hidden 'frontend' 'cmd.exe' @('/c', 'npm run dev -- --host 127.0.0.1 --port 5173 --strictPort') (Join-Path $root 'frontend')
        }
        foreach ($port in 8080, 5173) {
            for ($i = 0; $i -lt 90 -and -not (Test-Port $port); $i++) { Start-Sleep 1 }
        }
        Start-Process 'http://127.0.0.1:5173'
    }
} catch {
    "$(Get-Date -Format s) $_" | Add-Content (Join-Path $logs 'start-errors.log')
    throw
} finally {
    if ($started) {
        $old = if (Test-Path $pidFile) { @(Get-Content $pidFile -Raw | ConvertFrom-Json | ForEach-Object { $_ }) } else { @() }
        ConvertTo-Json @($old + $started) | Set-Content $pidFile -Encoding utf8
    }
}
