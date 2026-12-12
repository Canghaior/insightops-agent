@echo off
setlocal
if "%~2"=="" (
  echo Usage: local-stack.cmd start^|stop PRIVATE_DIRECTORY
  exit /b 2
)
python "%~dp0local-stack.py" "%~1" "%~f2"
exit /b %errorlevel%
