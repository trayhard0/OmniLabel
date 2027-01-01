@echo off
rem Double-click to open OmniLabel. The first time, it also sets everything up.
rem "--background" starts it quietly, which is what happens when you log in to Windows.
title OmniLabel
rem This folder is only there if an update was cut off halfway. The brackets matter: they make Windows read
rem all of this before the update script replaces this file.
if exist "%~dp0.old\scripts\update.ps1" (
    powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0.old\scripts\update.ps1" -Root "%~dp0." -Recover && "%~f0" %*
    pause
    exit /b 1
)
if "%~1"=="--background" (
    powershell -NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File "%~dp0scripts\start.ps1"
    exit /b
)
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0scripts\setup.ps1"
if errorlevel 1 pause
