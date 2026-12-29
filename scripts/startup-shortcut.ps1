# Creates the shortcut that starts OmniLabel's background services when you log in to Windows.
# The Auto-sync switch in the app runs this. Deleting the shortcut undoes it.
param([Parameter(Mandatory)][string]$Shortcut)
$ErrorActionPreference = 'Stop'

New-Item -ItemType Directory -Force (Split-Path $Shortcut) | Out-Null
$link = (New-Object -ComObject WScript.Shell).CreateShortcut($Shortcut)
$link.TargetPath = "$env:SystemRoot\System32\WindowsPowerShell\v1.0\powershell.exe"
$link.Arguments = "-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File `"$PSScriptRoot\start.ps1`""
$link.WorkingDirectory = Split-Path $PSScriptRoot
$link.WindowStyle = 7
$link.Description = 'Starts OmniLabel in the background so it can label new email'
$link.Save()
