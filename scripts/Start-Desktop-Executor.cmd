@echo off
setlocal
cd /d "%~dp0.."
python -X utf8 -m scripts.remote_executor.desktop
if errorlevel 1 pause
