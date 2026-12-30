@echo off
title AI Voice Commander
cd /d "%~dp0"
echo ========================================================
echo   AI VOICE COMMANDER - Live Voice Desktop Assistant
echo ========================================================
echo.
echo Starting backend server on http://127.0.0.1:8000 ...
echo Mobile LAN access enabled (0.0.0.0:8000) - open Settings in the app for your phone URL.
call .\.venv\Scripts\activate.bat
set CT2_VERBOSE=0
start "" http://127.0.0.1:8000
python -m uvicorn backend.main:app --host 0.0.0.0 --port 8000
pause

