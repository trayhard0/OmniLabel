# Gets OmniLabel ready and opens it. OmniLabel.cmd runs this on every double-click, so steps that are
# already done are skipped, and a setup that was interrupted picks up where it stopped.
$ErrorActionPreference = 'Stop'

$root = Split-Path $PSScriptRoot
$stateDir = if ($env:OMNILABEL_HOME) { $env:OMNILABEL_HOME } else { Join-Path $env:USERPROFILE '.omnilabel' }
$ml = Join-Path $root 'ml-service'
$venv = Join-Path $ml '.venv'
$venvPython = Join-Path $venv 'Scripts\python.exe'
$frontend = Join-Path $root 'frontend'

$log = Join-Path $stateDir 'logs\setup.log'
New-Item -ItemType Directory -Force (Split-Path $log) | Out-Null
Set-Content $log "Setup started $(Get-Date)"

function Say([string]$Text) { Write-Host ''; Write-Host $Text -ForegroundColor Cyan }

# Runs one step with a single line and a timer on screen. Everything the program prints goes to the log.
function Invoke-Step([string]$What, [string]$File, [string[]]$Arguments, [string]$Folder = $root) {
    $output = "$log.out"; $errors = "$log.err"
    $quoted = $Arguments | ForEach-Object { if ($_ -match '\s') { "`"$_`"" } else { $_ } }
    $process = Start-Process $File $quoted -WorkingDirectory $Folder -NoNewWindow -PassThru `
        -RedirectStandardOutput $output -RedirectStandardError $errors
    $null = $process.Handle  # without this, Windows PowerShell forgets the exit code
    $watch = [Diagnostics.Stopwatch]::StartNew()
    do {
        Write-Host ("`r  {0}  {1:m\:ss}" -f $What.PadRight(48), $watch.Elapsed) -NoNewline
    } while (-not $process.WaitForExit(1000))
    $process.WaitForExit()

    Add-Content $log "`n=== $What (exit code $($process.ExitCode))"
    $output, $errors | ForEach-Object { Get-Content $_ | Add-Content $log; Remove-Item $_ }
    if ($process.ExitCode -eq 0) { Write-Host '  done' -ForegroundColor Green; return }
    Write-Host '  failed' -ForegroundColor Red
    throw "Check your internet connection, then double-click OmniLabel again to continue. Details are in $log"
}

# Programs installed a moment ago are only on the saved PATH, not on the one this window started with
function Update-Path {
    $saved = [Environment]::GetEnvironmentVariable('Path', 'Machine'), [Environment]::GetEnvironmentVariable('Path', 'User')
    $env:Path = (@($env:Path) + $saved | Where-Object { $_ }) -join ';'
}

# What a program prints about its version, or nothing if it is missing or does not run
function Get-Output([string]$File, [string[]]$Arguments) {
    $old = $ErrorActionPreference
    $ErrorActionPreference = 'SilentlyContinue'
    try { (& $File @Arguments 2>&1 | Out-String).Trim() } catch { '' } finally { $ErrorActionPreference = $old }
}

function Test-Java {
    $compiler = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin\javac.exe' } else { 'javac' }
    (Get-Output $compiler '-version') -match 'javac (\d+)' -and [int]$Matches[1] -ge 17
}

function Find-Python {
    $installed = Join-Path $env:LOCALAPPDATA 'Programs\Python\Python314\python.exe'
    foreach ($try in @('py', '-3.14'), @('python'), @($installed)) {
        $path = Get-Output $try[0] (@($try | Select-Object -Skip 1) + @('-c', 'import sys; print(sys.executable if sys.version_info[:2] == (3, 14) else 0)'))
        if ($path -match '^[A-Za-z]:\\[^\r\n]+\.exe$') { return $path }
    }
}

function Test-Node { (Get-Output 'node' '--version') -match '^v(\d+)' -and [int]$Matches[1] -ge 22 }

function Install-Programs {
    Update-Path
    $missing = @()
    if (-not (Test-Java)) { $missing += [pscustomobject]@{ name = 'Java 21'; id = 'EclipseAdoptium.Temurin.21.JDK'; site = 'https://adoptium.net/' } }
    if (-not (Test-Path $venvPython) -and -not (Find-Python)) { $missing += [pscustomobject]@{ name = 'Python 3.14'; id = 'Python.Python.3.14'; site = 'https://www.python.org/downloads/' } }
    if (-not (Test-Node)) { $missing += [pscustomobject]@{ name = 'Node.js'; id = 'OpenJS.NodeJS.LTS'; site = 'https://nodejs.org/' } }
    if (-not $missing) { return }

    Say 'OmniLabel needs these free programs, which are not on this computer yet:'
    $missing | ForEach-Object { Write-Host "  $($_.name)  ($($_.site))" }
    if (-not (Get-Command winget -ErrorAction SilentlyContinue)) {
        throw 'Windows cannot install them for you here. Install them from the links above, then double-click OmniLabel again.'
    }
    Write-Host 'Windows can install them now, and may ask for your permission. This also accepts their licenses.'
    if ((Read-Host 'Install them? (y/n)') -notmatch '^\s*y') { throw 'Nothing was installed. Double-click OmniLabel again when you are ready.' }
    foreach ($program in $missing) {
        Say "Installing $($program.name)..."
        & winget install --id $program.id --exact --source winget --accept-package-agreements --accept-source-agreements
    }
    Update-Path
    $left = @()
    if (-not (Test-Java)) { $left += if ($env:JAVA_HOME) { "Java 17 or newer (the JAVA_HOME setting points to $env:JAVA_HOME)" } else { 'Java' } }
    if (-not (Test-Path $venvPython) -and -not (Find-Python)) { $left += 'Python 3.14' }
    if (-not (Test-Node)) { $left += 'Node.js' }
    if ($left) { throw "Still missing: $($left -join ', '). Restart your computer and double-click OmniLabel again, or install it from the link above." }
}

# Runs a step only when the files it depends on have changed since it last finished
function Invoke-Once([string]$Marker, [string[]]$DependsOn, [scriptblock]$Step) {
    $hash = ($DependsOn | ForEach-Object { (Get-FileHash $_).Hash }) -join ' '
    if ((Test-Path $Marker) -and (Get-Content $Marker -Raw).Trim() -eq $hash) { return }
    & $Step
    Set-Content $Marker $hash
}

function Install-Packages {
    if (-not (Test-Path $venvPython)) {
        Invoke-Step 'Preparing Python' (Find-Python) @('-m', 'venv', $venv)
    }
    Invoke-Once (Join-Path $venv 'omnilabel-setup.txt') (Join-Path $ml 'requirements.txt'), (Join-Path $ml 'constraints.txt') {
        Invoke-Step 'Getting Python packages (takes several minutes)' $venvPython @('-m', 'pip', 'install', '--disable-pip-version-check', '-r', 'requirements.txt') $ml
        Invoke-Step 'Getting the language model' $venvPython @('-c', 'import embedder; embedder.get_embedder()') $ml
    }
    Invoke-Once (Join-Path $frontend 'node_modules\omnilabel-setup.txt') (Join-Path $frontend 'pnpm-lock.yaml') {
        Invoke-Step 'Getting the page packages' 'npx.cmd' @('--yes', 'pnpm@12.9.1', 'install', '--frozen-lockfile') $frontend
    }
}

function Connect-Google {
    $secret = Join-Path $stateDir 'client_secret.json'
    if (Test-Path $secret) { return }
    New-Item -ItemType Directory -Force $stateDir | Out-Null
    $downloads = (Get-ItemProperty 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Explorer\Shell Folders').'{374DE290-123F-4565-9164-39C4925E467B}'
    if (-not $downloads) { $downloads = Join-Path $env:USERPROFILE 'Downloads' }

    Say 'Last step: let OmniLabel use your Gmail'
    Write-Host @'
Google only lets a program read your mail if it is registered with them. You will make your own private
registration, which is free. Two Google pages will open. Use the Gmail account you want to organize for both.

Page 1: create the registration
  1. Sign in, and accept Google's terms if it asks. You can ignore any free trial offer.
  2. Let it create a new project. If it asks, the app name is OmniLabel and the support email is your own.
  3. Application type: Desktop app. Leave the AI-powered agent box unticked.
  4. Accept the terms and click Continue.
  5. Click Download JSON before closing that window. Google only offers it once.
'@
    $since = Get-Date
    Read-Host 'Press Enter to open page 1' | Out-Null
    Start-Process 'https://console.cloud.google.com/auth/overview/personal'
    Write-Host 'Waiting for the file to appear in your Downloads folder. Leave this window open...'
    while (-not (Test-Path $secret)) {
        Start-Sleep 2
        $file = Get-ChildItem $downloads -Filter 'client_secret*.json' -ErrorAction SilentlyContinue |
            Where-Object LastWriteTime -gt $since | Sort-Object LastWriteTime -Descending | Select-Object -First 1
        if (-not $file) { continue }
        try { $isDesktop = [bool](Get-Content $file.FullName -Raw | ConvertFrom-Json).installed } catch { continue }
        if ($isDesktop) {
            Move-Item $file.FullName $secret
        } else {
            Write-Host 'That file is not for a Desktop app. Please make another one and choose Desktop app.' -ForegroundColor Yellow
            $since = Get-Date
        }
    }
    Write-Host 'Got it.' -ForegroundColor Green
    Write-Host ''
    Write-Host 'Page 2: turn on Gmail. Check that the project name at the top is the one you just made, then click Enable.'
    Read-Host 'Press Enter to open page 2' | Out-Null
    Start-Process 'https://console.cloud.google.com/apis/library/gmail.googleapis.com'
    Read-Host 'Press Enter here once you have clicked Enable' | Out-Null
}

try {
    Install-Programs
    Install-Packages
    Connect-Google
    Say 'Opening OmniLabel. The first time takes a minute or two...'
    & (Join-Path $PSScriptRoot 'start.ps1') -Open 6>&1 | Add-Content $log
} catch {
    Write-Host ''
    Write-Host $_.Exception.Message -ForegroundColor Red
    exit 1
}
