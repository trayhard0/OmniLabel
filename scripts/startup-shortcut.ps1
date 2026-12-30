# Creates the shortcut that starts OmniLabel's background services when you log in to Windows.
# Turning on Auto-sync in the app runs this. Deleting the shortcut undoes it.
#
# It points at OmniLabel.cmd instead of powershell.exe so that Task Manager does not just say "powershell".
# A small OmniLabel.exe was tried first. It is unsigned, and Smart App Control in Windows 11 blocked 1 of 9
# identical builds, which would have left some people with an app that silently never starts.
param([Parameter(Mandatory)][string]$Shortcut)
$ErrorActionPreference = 'Stop'

$root = Split-Path $PSScriptRoot
New-Item -ItemType Directory -Force (Split-Path $Shortcut) | Out-Null
$link = (New-Object -ComObject WScript.Shell).CreateShortcut($Shortcut)
$link.TargetPath = Join-Path $root 'OmniLabel.cmd'
$link.Arguments = '--background'
$link.WorkingDirectory = $root
$link.WindowStyle = 7
$link.IconLocation = Join-Path $root 'frontend\public\favicon.ico'
$link.Description = 'Starts OmniLabel in the background so it can label new email'
$link.Save()
