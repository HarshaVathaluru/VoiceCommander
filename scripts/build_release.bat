@echo off
title AI Voice Commander - Release Build Pipeline
echo ======================================================================
echo           BUILDING AI VOICE COMMANDER RELEASE ARTIFACTS
echo ======================================================================
echo.

set ELECTRON_RUN_AS_NODE=

echo [1/3] Building React + TypeScript Frontend...
call npm run build:frontend
if %ERRORLEVEL% NEQ 0 (
    echo [ERROR] Frontend build failed!
    exit /b %ERRORLEVEL%
)

echo [2/3] Compiling Electron TypeScript Main Process...
call npm run build:electron
if %ERRORLEVEL% NEQ 0 (
    echo [ERROR] Electron build failed!
    exit /b %ERRORLEVEL%
)

echo [3/3] Running Full Test Suite...
set PYTHONPATH=.
call "%~dp0..\.venv\Scripts\python.exe" -m pytest tests -v
if %ERRORLEVEL% NEQ 0 (
    echo [ERROR] Tests failed!
    exit /b %ERRORLEVEL%
)

echo.
echo ======================================================================
echo [SUCCESS] Release build complete! All tests passing and assets compiled.
echo Run 'start_voice_commander.bat' to launch the application.
echo ======================================================================

