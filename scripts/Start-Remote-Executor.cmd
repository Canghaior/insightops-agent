@echo off
setlocal
title InsightOps - Desktop executor
cd /d "%~dp0.."
python -X utf8 -m scripts.remote_executor wizard
echo.
pause
