# Gets OmniLabel ready and opens it. OmniLabel.cmd runs this on every double-click, so steps that are
# already done are skipped, and a setup that was interrupted picks up where it stopped.
#
#   -Prepare   only installs the packages, without asking anything or opening OmniLabel. For update.ps1.
param([switch]$Prepare)
$ErrorActionPreference = 'Stop'

$root = Split-Path $PSScriptRoot
$stateDir = if ($env:OMNILABEL_HOME) { $env:OMNILABEL_HOME } else { Join-Path $env:USERPROFILE '.omnilabel' }
$ml = Join-Path $root 'ml-service'
$venv = Join-Path $ml '.venv'
$venvPython = Join-Path $venv 'Scripts\python.exe'
$frontend = Join-Path $root 'frontend'
# Downloads from GitHub Releases come already built, so they need no Node.js and no Java compiler
$isRelease = Test-Path (Join-Path $root 'version.txt')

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
    if ($Prepare) { throw 'The new version could not be installed. Check your internet connection and try again.' }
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
    $program = if ($isRelease) { 'java' } else { 'javac' }
    if ($env:JAVA_HOME) { $program = Join-Path $env:JAVA_HOME "bin\$program.exe" }
    (Get-Output $program '--version') -match '^(?:javac|java|openjdk) (\d+)' -and [int]$Matches[1] -ge 17
}

function Find-Python {
    $installed = Join-Path $env:LOCALAPPDATA 'Programs\Python\Python314\python.exe'
    foreach ($try in @('py', '-3.14'), @('python'), @($installed)) {
        $path = Get-Output $try[0] (@($try | Select-Object -Skip 1) + @('-c', 'import sys; print(sys.executable if sys.version_info[:2] == (3, 14) else 0)'))
        if ($path -match '^[A-Za-z]:\\[^\r\n]+\.exe$') { return $path }
    }
}

function Test-Node {
    if ($isRelease) { return $true }
    (Get-Output 'node' '--version') -match '^v(\d+)' -and [int]$Matches[1] -ge 22
}

function Install-Programs {
    Update-Path
    $missing = @()
    if (-not (Test-Java)) { $missing += [pscustomobject]@{ name = 'Java 21'; id = $(if ($isRelease) { 'EclipseAdoptium.Temurin.21.JRE' } else { 'EclipseAdoptium.Temurin.21.JDK' }); site = 'https://adoptium.net/' } }
    if (-not (Test-Path $venvPython) -and -not (Find-Python)) { $missing += [pscustomobject]@{ name = 'Python 3.14'; id = 'Python.Python.3.14'; site = 'https://www.python.org/downloads/' } }
    if (-not (Test-Node)) { $missing += [pscustomobject]@{ name = 'Node.js'; id = 'OpenJS.NodeJS.LTS'; site = 'https://nodejs.org/' } }
    if (-not $missing) { return }
    if ($Prepare) { throw "The new version also needs $($missing.name -join ' and '), so it has to be installed by hand." }

    Say 'OmniLabel needs these free programs, which are not on this computer yet:'
    $missing | ForEach-Object { Write-Host "  $($_.name)  ($($_.site))" }
    if (-not (Get-Command winget -ErrorAction SilentlyContinue)) {
        throw 'Windows cannot install them for you here. Install them from the links above, then double-click OmniLabel again.'
    }
    Write-Host 'Windows can install them now, and may ask for your permission. This also accepts their licenses.'
    # The quotes matter: with nobody there to answer, Read-Host returns nothing, which must not count as a yes
    if ("$(Read-Host 'Install them? (y/n)')" -notmatch '^\s*y') { throw 'Nothing was installed. Double-click OmniLabel again when you are ready.' }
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
    if ($isRelease) { return }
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
  2. Let it create a new project.
  3. Application type: Desktop app. Leave the AI-powered agent box unticked.
  4. Name the app OmniLabel. If it asks for a support email, use your own.
  5. Accept the terms and click Continue.
  6. Click Download JSON before closing that window. Google only offers it once.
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

# Opening a newer version, or the same one from a new place, takes over from the copy used before
function Switch-Version {
    $last = Join-Path $stateDir 'release.txt'
    if (-not $isRelease -or -not (Test-Path $last)) { return }
    if ((Get-Content $last -Raw).Trim() -eq "$(Get-Content (Join-Path $root 'version.txt')) $root") { return }
    Say 'Switching to this version. Your labels are kept.'
    & (Join-Path $PSScriptRoot 'stop.ps1') 6>&1 | Add-Content $log
    Start-Sleep 2
    $shortcut = Join-Path ([Environment]::GetFolderPath('Startup')) 'OmniLabel.lnk'
    if (Test-Path $shortcut) { & (Join-Path $PSScriptRoot 'startup-shortcut.ps1') -Shortcut $shortcut }
}

try {
    Install-Programs
    Install-Packages
    if ($Prepare) { return }
    Connect-Google
    Switch-Version
    Say 'Opening OmniLabel. The first time takes a minute or two...'
    & (Join-Path $PSScriptRoot 'start.ps1') -Open 6>&1 | Add-Content $log
} catch {
    if ($Prepare) { throw }
    Write-Host ''
    Write-Host $_.Exception.Message -ForegroundColor Red
    exit 1
}
