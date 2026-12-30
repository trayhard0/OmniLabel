@echo off
rem Double-click to open OmniLabel. The first time, it also sets everything up.
rem "--background" starts it quietly, which is what happens when you log in to Windows.
title OmniLabel
if "%~1"=="--background" (
    powershell -NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File "%~dp0scripts\start.ps1"
    exit /b
)
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0scripts\setup.ps1"
if errorlevel 1 pause
