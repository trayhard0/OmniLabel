# Builds release\OmniLabel.zip, the ready-to-run download for GitHub Releases. The backend and the page
# are already built in it, so people need neither Node.js nor a Java compiler.
#
#   powershell -ExecutionPolicy Bypass -File scripts\make-release.ps1 -Version 1.0.0
param([Parameter(Mandatory)][ValidatePattern('^\d+\.\d+\.\d+$')][string]$Version)
$ErrorActionPreference = 'Stop'

$root = Split-Path $PSScriptRoot
$out = Join-Path $root 'release'
$app = Join-Path $out 'OmniLabel'
if (git -C $root status --porcelain) { Write-Warning 'This includes changes that are not committed. Commit them and run this again before publishing.' }

function Invoke-Build([string]$Folder, [string]$Command) {
    Push-Location (Join-Path $root $Folder)
    try { cmd /c $Command } finally { Pop-Location }
    if ($LASTEXITCODE -ne 0) { throw "Failed: $Command" }
}
Invoke-Build 'frontend' 'npm run build'
Invoke-Build 'backend' '.\mvnw.cmd -q clean package'

if (Test-Path $out) { Remove-Item $out -Recurse -Force }
'scripts', 'backend', 'frontend', 'ml-service' | ForEach-Object { New-Item -ItemType Directory -Force (Join-Path $app $_) | Out-Null }
# Only what is named here goes in, so private files in the project folder cannot end up in a release
Copy-Item "$root\OmniLabel.cmd", "$root\LICENSE" $app
'setup', 'start', 'stop', 'startup-shortcut', 'update' | ForEach-Object { Copy-Item "$root\scripts\$_.ps1" "$app\scripts" }
Copy-Item (Get-ChildItem "$root\backend\target\backend-*.jar" | Select-Object -First 1).FullName "$app\backend\omnilabel.jar"
Copy-Item "$root\frontend\dist" "$app\frontend" -Recurse
# The Windows startup shortcut gets its icon here
New-Item -ItemType Directory "$app\frontend\public" | Out-Null
Copy-Item "$root\frontend\public\favicon.ico" "$app\frontend\public"
'app', 'classifier', 'config', 'embedder', 'label_model', 'vector_store' | ForEach-Object { Copy-Item "$root\ml-service\$_.py" "$app\ml-service" }
Copy-Item "$root\ml-service\requirements.txt", "$root\ml-service\constraints.txt" "$app\ml-service"
Set-Content "$app\version.txt" $Version -Encoding ascii

& "$env:SystemRoot\System32\tar.exe" -a -c -f "$out\OmniLabel.zip" -C $out OmniLabel
if ($LASTEXITCODE -ne 0) { throw 'Could not create the ZIP' }
Write-Host "Built $out\OmniLabel.zip, version $Version, $([math]::Round((Get-Item "$out\OmniLabel.zip").Length / 1MB)) MB"
