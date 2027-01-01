# Replaces OmniLabel with the newer version that the app downloaded into the .new folder, when someone
# clicks "Update now". It runs from the new version, so a release can change how it gets installed.
#
# The old version keeps running while the new one is prepared. Then the two switch places by renaming
# folders, which is quick and can be undone. The old version is only deleted once the new one answers.
#
#   -Recover   puts the old version back after a switch was cut off, for example by a power cut.
#              OmniLabel.cmd runs this if it finds an .old folder.
param([Parameter(Mandatory)][string]$Root, [switch]$Recover)
$ErrorActionPreference = 'Stop'

$Root = [IO.Path]::GetFullPath($Root)
$new = Join-Path $Root '.new'
$old = Join-Path $Root '.old'
$trash = Join-Path $Root '.trash'
$stateDir = if ($env:OMNILABEL_HOME) { $env:OMNILABEL_HOME } else { Join-Path $env:USERPROFILE '.omnilabel' }
$work = Join-Path $stateDir 'update'
$backup = Join-Path $work 'backup'
$log = Join-Path $stateDir 'logs\update.log'
New-Item -ItemType Directory -Force $work, (Split-Path $log) | Out-Null
# The backend that started this may have been told to work offline, and a new version can need downloads
Remove-Item Env:HF_HUB_OFFLINE -ErrorAction SilentlyContinue

function Write-Log([string]$Text) { "$(Get-Date -Format s) $Text" | Add-Content $log -Encoding utf8 }

# The page shows this. It is read while it is written, so it is swapped in whole.
function Write-Status([string]$State, [string]$Message = '') {
    Write-Log "$State $Message"
    $file = Join-Path $work 'status.json'
    [IO.File]::WriteAllText("$file.tmp", (ConvertTo-Json @{ state = $State; message = $Message; version = $version }))
    Move-Item "$file.tmp" $file -Force
}

# Windows refuses to rename a folder while a program uses it, and antivirus programs do that for a moment
function Invoke-Retry([scriptblock]$Action) {
    for ($i = 1; ; $i++) {
        try { & $Action; return } catch { if ($i -ge 15) { throw }; Start-Sleep 1 }
    }
}

# rd is much faster than Remove-Item here, and the prefix allows long paths
function Remove-Folder([string]$Path) {
    if (Test-Path $Path) { cmd /c "rd /s /q `"\\?\$Path`"" 2>&1 | Out-Null }
}

# The scripts folder is itself moved around, so look for it each time
function Invoke-Script([string]$Name) {
    $script = $Root, $old, $new | ForEach-Object { Join-Path $_ "scripts\$Name.ps1" } | Where-Object { Test-Path $_ } | Select-Object -First 1
    & $script 6>&1 | ForEach-Object { Write-Log "  $_" }
}

# Folders are renamed. Files are copied over, so that OmniLabel.cmd exists at every moment.
function Move-Part([string]$Name, [string]$From, [string]$To) {
    $source = Join-Path $From $Name
    $target = Join-Path $To $Name
    if (Test-Path $source -PathType Container) {
        Invoke-Retry { [IO.Directory]::Move($source, $target) }
    } elseif (Test-Path $source) {
        Invoke-Retry { Copy-Item $source $target -Force }
    }
}

# The scripts folder goes first, and comes back last. So as long as anything is moved, .old has this script.
function Switch-ToNew {
    $names = @('scripts') + @(Get-ChildItem $new -Force | ForEach-Object Name | Where-Object { $_ -ne 'scripts' })
    Remove-Folder $old
    New-Item -ItemType Directory $old | Out-Null
    $names | ForEach-Object { Move-Part $_ $Root $old }
    $names | ForEach-Object { Move-Part $_ $new $Root }
}

function Switch-ToOld {
    Invoke-Script 'stop'
    New-Item -ItemType Directory -Force $new | Out-Null
    $names = @(Get-ChildItem $old -Force | ForEach-Object Name | Where-Object { $_ -ne 'scripts' }) + @('scripts')
    foreach ($name in $names) {
        if (-not (Test-Path (Join-Path $old $name))) { continue }
        if (Test-Path (Join-Path $Root $name) -PathType Container) { Move-Part $name $Root $new }
        Move-Part $name $old $Root
    }
    # The new version may have changed the database in a way the old one cannot read
    if (Test-Path $backup) { Get-ChildItem $backup -Force | Copy-Item -Destination $stateDir -Recurse -Force }
    Remove-Folder $old
    Remove-Folder $new
    Remove-Folder $backup
}

function Backup-Data {
    Remove-Folder $backup
    New-Item -ItemType Directory $backup | Out-Null
    'data', 'vectors.db' | ForEach-Object { Join-Path $stateDir $_ } | Where-Object { Test-Path $_ } |
        ForEach-Object { Invoke-Retry { Copy-Item $_ $backup -Recurse -Force } }
}

# Both services have to answer, and the backend has to be the new version
function Wait-ForVersion([string]$Version) {
    $until = (Get-Date).AddMinutes(5)
    while ((Get-Date) -lt $until) {
        try {
            $ports = Get-Content (Join-Path $stateDir 'ports.json') -Raw | ConvertFrom-Json
            $page = Invoke-RestMethod "http://127.0.0.1:$($ports.page)/api/update" -TimeoutSec 5
            $ml = Invoke-RestMethod "http://127.0.0.1:$($ports.ml)/health" -TimeoutSec 5
            if ($page.current -eq $Version -and $ml.status -eq 'ok') { return }
        } catch { }
        $processes = Get-Content (Join-Path $stateDir 'processes.json') -Raw | ConvertFrom-Json | ForEach-Object { $_ }
        if ($processes | Where-Object { -not (Get-Process -Id $_.id -ErrorAction SilentlyContinue) }) { throw "Version $Version stopped" }
        Start-Sleep 1
    }
    throw "Version $Version did not answer"
}

# Held until this script ends, however it ends. It keeps two updates apart and tells the app that one is running.
function Lock-Update {
    $until = (Get-Date).AddMinutes($(if ($Recover) { 10 } else { 0 }))
    while ($true) {
        try { return [IO.File]::Open((Join-Path $work 'lock'), 'OpenOrCreate', 'ReadWrite', 'None') }
        catch { if ((Get-Date) -ge $until) { throw 'Another update is running' }; Start-Sleep 1 }
    }
}

$lock = Lock-Update
try {
    if ($Recover) {
        # If an update was running after all, it has finished by now and there is nothing to put back
        if (Test-Path (Join-Path $old 'scripts')) {
            $version = (Get-Content (Join-Path $work 'status.json') -Raw | ConvertFrom-Json).version
            Write-Host 'The last update was interrupted. Putting the previous version back...'
            Switch-ToOld
            Write-Status 'failed' 'The update was interrupted, so the previous version was put back. You can try again.'
        }
        return
    }

    $version = (Get-Content (Join-Path $new 'version.txt') -Raw).Trim()
    Write-Log "Updating $Root to $version"
    Write-Status 'installing'
    try {
        & (Join-Path $new 'scripts\setup.ps1') -Prepare 6>&1 | Out-Null
    } catch {
        Write-Log $_
        Remove-Folder $new
        Write-Status 'failed' "$_ Nothing was changed."
        return
    }

    Write-Status 'restarting'
    try {
        Invoke-Script 'stop'
        Backup-Data
        Switch-ToNew
        Invoke-Script 'start'
        Wait-ForVersion $version
    } catch {
        Write-Log $_
        if (Test-Path (Join-Path $old 'scripts')) { Switch-ToOld }
        Write-Status 'failed' 'The new version did not work, so the previous one was put back. Nothing was lost.'
        Invoke-Script 'start'
        return
    }

    # Renaming first, because a half-deleted .old must never be put back
    Invoke-Retry { [IO.Directory]::Move($old, $trash) }
    Write-Status 'idle'
    Remove-Folder $backup
    Remove-Folder $trash
    Remove-Folder $new
    Write-Log 'Done'
} catch {
    Write-Log $_
    throw
} finally {
    $lock.Dispose()
}
