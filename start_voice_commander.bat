@echo off
title AI Voice Commander - Universal Desktop Operator
echo ======================================================================
echo           AI VOICE COMMANDER - WINDOWS DESKTOP OPERATOR
echo ======================================================================
echo.

:: Clear electron run as node variable to ensure GUI electron launches cleanly
set ELECTRON_RUN_AS_NODE=

:: Check if virtual environment exists
if not exist "%~dp0.venv\Scripts\python.exe" (
    echo [ERROR] Python virtual environment not found in .venv!
    echo Please create the virtual environment and install requirements.
    pause
    exit /b 1
)

echo [1/2] Launching AI Voice Commander Backend (FastAPI + Voice Loop)...
start /b "" "%~dp0.venv\Scripts\python.exe" -m uvicorn backend.main:app --host 127.0.0.1 --port 8000

:: Wait 2 seconds for backend initialization
timeout /t 2 /nobreak >nul

echo [2/2] Launching Native Desktop Interface (Electron)...
start "" "%~dp0node_modules\electron\dist\electron.exe" "%~dp0dist\electron\main.js"

echo.
echo AI Voice Commander is running!
echo Access via Desktop Window or Web Browser at http://127.0.0.1:8000/
echo.

