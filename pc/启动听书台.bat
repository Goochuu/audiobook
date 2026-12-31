@echo off
chcp 65001 >nul
cd /d "%~dp0"
set "PY_EXE=%~dp0..\poem-review\poem-recite-tool\.venv\Scripts\python.exe"
if not exist "%PY_EXE%" set "PY_EXE=%~dp0..\poem-recite-tool\.venv\Scripts\python.exe"
if not exist "%PY_EXE%" set "PY_EXE=%~dp0.venv\Scripts\python.exe"
if not exist "%PY_EXE%" (
    echo [ERROR] Python venv not found. Checked poem-review\poem-recite-tool\.venv and .venv
    pause
    exit /b 1
)
"%PY_EXE%" server.py --open-browser
if errorlevel 1 pause
