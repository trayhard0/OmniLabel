# Starts OmniLabel's ML service and backend in the background. Safe to run twice: anything already
# running is left alone. Logs and process IDs go to %USERPROFILE%\.omnilabel.
#
#   scripts\start.ps1          background services only (what runs when you log in to Windows)
#   scripts\start.ps1 -Open    also open the page
param([switch]$Open)
$ErrorActionPreference = 'Stop'

$root = Split-Path $PSScriptRoot
$stateDir = if ($env:OMNILABEL_HOME) { $env:OMNILABEL_HOME } else { Join-Path $env:USERPROFILE '.omnilabel' }
$logs = Join-Path $stateDir 'logs'
$pidFile = Join-Path $stateDir 'processes.json'
$portFile = Join-Path $stateDir 'ports.json'
# Downloads from GitHub Releases come already built and have a version.txt
$isRelease = Test-Path (Join-Path $root 'version.txt')
New-Item -ItemType Directory -Force $logs, (Join-Path $stateDir 'app') | Out-Null

function Test-Port([int]$Port) {
    [bool](Get-NetTCPConnection -State Listen -LocalPort $Port -ErrorAction SilentlyContinue)
}

# What this user already has running. It goes by the recorded processes and not by which ports are busy,
# because a busy port can belong to another program, or to someone else's OmniLabel on the same computer.
function Get-Running([string]$Name) {
    if (-not (Test-Path $pidFile)) { return }
    Get-Content $pidFile -Raw | ConvertFrom-Json | ForEach-Object { $_ } | Where-Object {
        $p = Get-Process -Id $_.id -ErrorAction SilentlyContinue
        (-not $Name -or $_.name -eq $Name) -and $p -and $p.StartTime.ToFileTimeUtc().ToString() -eq $_.started
    }
}

# The same port as last time if possible, so bookmarks keep working. Otherwise the next one that is free.
function Find-Port([int]$Last, [int]$Default) {
    $tries = @($Last) + (0..49 | ForEach-Object { $Default + 2 * $_ }) | Where-Object { $_ }
    foreach ($port in $tries) {
        if (Test-Port $port) { continue }
        # Windows can also reserve ports, for example for Docker, and only trying one shows that
        $listener = New-Object Net.Sockets.TcpListener ([Net.IPAddress]::Loopback, $port)
        try { $listener.Start(); return $port } catch { } finally { $listener.Stop() }
    }
    throw 'There is no free port for OmniLabel to use'
}

function Start-Hidden([string]$Name, [int]$Port, [string]$File, [string[]]$Arguments, [string]$Dir) {
    $p = Start-Process $File $Arguments -WorkingDirectory $Dir -WindowStyle Hidden -PassThru `
        -RedirectStandardOutput (Join-Path $logs "$Name.log") -RedirectStandardError (Join-Path $logs "$Name.err.log")
    # The start time guards against stopping an unrelated process that later reuses the ID
    $entry = [pscustomobject]@{ name = $Name; id = $p.Id; started = $p.StartTime.ToFileTimeUtc().ToString(); port = $Port }
    ConvertTo-Json @(@(Get-Running) + $entry) | Set-Content $pidFile -Encoding utf8
    Write-Host "Started $Name on port $Port"
}

function Get-Newest([string[]]$Paths) {
    (Get-ChildItem $Paths -Recurse -File | Sort-Object LastWriteTime -Descending | Select-Object -First 1).LastWriteTime
}

try {
    # Versions before 1.0.1 did not record their ports, so restart those
    if (Get-Running | Where-Object { -not $_.port }) { & (Join-Path $PSScriptRoot 'stop.ps1') }

    $last = if (Test-Path $portFile) { Get-Content $portFile -Raw | ConvertFrom-Json }
    $ml = Get-Running 'ml-service' | Select-Object -First 1
    if ($ml) {
        $mlPort = $ml.port
        Write-Host "The ML service is already running on port $mlPort"
    } else {
        $mlPort = Find-Port $last.ml 8766
        # Use the downloaded model as is, so starting up does not need the internet
        $cache = if ($env:HF_HOME) { $env:HF_HOME } else { Join-Path $env:USERPROFILE '.cache\huggingface' }
        if (Test-Path (Join-Path $cache 'hub\models--sentence-transformers--all-MiniLM-L6-v2\snapshots')) { $env:HF_HUB_OFFLINE = '1' }
        Start-Hidden 'ml-service' $mlPort (Join-Path $root 'ml-service\.venv\Scripts\python.exe') `
            @('-m', 'uvicorn', 'app:app', '--host', '127.0.0.1', '--port', "$mlPort") (Join-Path $root 'ml-service')
    }

    # The backend serves the built page, so it has to be ready before the backend starts
    $frontend = Join-Path $root 'frontend'
    $page = Join-Path $frontend 'dist\index.html'
    $sources = 'src', 'public', 'index.html', 'package.json', 'vite.config.ts' | ForEach-Object { Join-Path $frontend $_ }
    if (-not $isRelease -and (-not (Test-Path $page) -or (Get-Newest $sources) -gt (Get-Item $page).LastWriteTime)) {
        Write-Host 'Building the page...'
        Push-Location $frontend
        try { cmd /c "npm run build > `"$logs\page-build.log`" 2>&1" } finally { Pop-Location }
        if ($LASTEXITCODE -ne 0) { Write-Host "Building the page failed, see $logs\page-build.log" }
    }

    $running = Get-Running 'backend' | Select-Object -First 1
    if ($running -and $last.ml -ne $mlPort) {
        # The ML service had to move, and a running backend would keep looking for it in the old place
        taskkill /PID $running.id /T /F | Out-Null
        Wait-Process -Id $running.id -Timeout 10 -ErrorAction SilentlyContinue
        $running = $null
    }
    if ($running) {
        $pagePort = $running.port
        Write-Host "The backend is already running on port $pagePort"
    } else {
        $pagePort = Find-Port $last.page 8765
        $backend = Join-Path $root 'backend'
        $options = @("--server.port=$pagePort", "--ml.service.url=http://127.0.0.1:$mlPort")
        $builtPath = Join-Path $backend 'target\backend-*.jar'
        if ($isRelease) {
            $builtPath = Join-Path $backend 'omnilabel.jar'
            # Kept outside the OmniLabel folder, so labels survive replacing it with a newer version
            $database = (Join-Path $stateDir 'data\omnilabel-db').Replace('\', '/')
            $options += @("`"--spring.datasource.url=jdbc:h2:file:$database;AUTO_SERVER=TRUE;DB_CLOSE_DELAY=-1`"")
        }
        $built = Get-ChildItem $builtPath -ErrorAction SilentlyContinue | Select-Object -First 1
        if (-not $isRelease -and (-not $built -or (Get-Newest (Join-Path $backend 'src\main'), (Join-Path $backend 'pom.xml')) -gt $built.LastWriteTime)) {
            Write-Host 'Building the backend...'
            Push-Location $backend
            try { cmd /c "`"$backend\mvnw.cmd`" -q -DskipTests package > `"$logs\build.log`" 2>&1" } finally { Pop-Location }
            if ($LASTEXITCODE -ne 0) { Write-Host "Build failed, see $logs\build.log" }
            $built = Get-ChildItem $builtPath -ErrorAction SilentlyContinue | Select-Object -First 1
        }
        if (-not $built) { throw 'There is no backend build to run' }
        # Run a copy, because Windows locks a running jar and that would break the next build
        $jar = Join-Path $stateDir 'app\omnilabel.jar'
        Copy-Item $built.FullName $jar -Force
        $java = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin\java.exe' } else { 'java' }
        Start-Hidden 'backend' $pagePort $java (@('-Xmx512m', '-jar', "`"$jar`"") + $options) $backend
        if ($isRelease) { Set-Content (Join-Path $stateDir 'release.txt') "$(Get-Content (Join-Path $root 'version.txt')) $root" -Encoding utf8 }
    }

    [pscustomobject]@{ page = $pagePort; ml = $mlPort } | ConvertTo-Json | Set-Content $portFile -Encoding utf8

    if ($Open) {
        for ($i = 0; $i -lt 90 -and (Get-Running 'backend') -and -not (Test-Port $pagePort); $i++) { Start-Sleep 1 }
        if (-not (Test-Port $pagePort)) { throw "OmniLabel could not start. Details are in $logs\backend.log" }
        Start-Process "http://127.0.0.1:$pagePort"
    }
} catch {
    "$(Get-Date -Format s) $_" | Add-Content (Join-Path $logs 'start-errors.log')
    throw
}
