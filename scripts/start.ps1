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
# Downloads from GitHub Releases come already built and have a version.txt
$isRelease = Test-Path (Join-Path $root 'version.txt')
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

function Get-Newest([string[]]$Paths) {
    (Get-ChildItem $Paths -Recurse -File | Sort-Object LastWriteTime -Descending | Select-Object -First 1).LastWriteTime
}

$started = @()
try {
    if (Test-Port 8000) {
        Write-Host 'The ML service is already running (port 8000 is in use)'
    } else {
        # Use the downloaded model as is, so starting up does not need the internet
        $cache = if ($env:HF_HOME) { $env:HF_HOME } else { Join-Path $env:USERPROFILE '.cache\huggingface' }
        if (Test-Path (Join-Path $cache 'hub\models--sentence-transformers--all-MiniLM-L6-v2\snapshots')) { $env:HF_HUB_OFFLINE = '1' }
        Start-Hidden 'ml-service' (Join-Path $root 'ml-service\.venv\Scripts\python.exe') `
            @('-m', 'uvicorn', 'app:app', '--host', '127.0.0.1', '--port', '8000') (Join-Path $root 'ml-service')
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

    if (Test-Port 8080) {
        Write-Host 'The backend is already running (port 8080 is in use)'
    } else {
        $backend = Join-Path $root 'backend'
        $options = @()
        $builtPath = Join-Path $backend 'target\backend-*.jar'
        if ($isRelease) {
            $builtPath = Join-Path $backend 'omnilabel.jar'
            # Kept outside the OmniLabel folder, so labels survive replacing it with a newer version
            $database = (Join-Path $stateDir 'data\omnilabel-db').Replace('\', '/')
            $options = @("`"--spring.datasource.url=jdbc:h2:file:$database;AUTO_SERVER=TRUE;DB_CLOSE_DELAY=-1`"")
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
        Start-Hidden 'backend' $java (@('-Xmx512m', '-jar', "`"$jar`"") + $options) $backend
        if ($isRelease) { Set-Content (Join-Path $stateDir 'release.txt') "$(Get-Content (Join-Path $root 'version.txt')) $root" -Encoding utf8 }
    }

    if ($Open) {
        for ($i = 0; $i -lt 90 -and -not (Test-Port 8080); $i++) { Start-Sleep 1 }
        Start-Process 'http://127.0.0.1:8080'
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
