@echo off
setlocal
cd /d "%~dp0.."
title InsightOps - Site monitor
python -X utf8 -m scripts.remote_executor.monitor --watch
if errorlevel 1 pause
