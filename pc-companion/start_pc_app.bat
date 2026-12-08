@echo off
setlocal
chcp 65001 >nul
echo Starting MyReader Desktop...
python -B "%~dp0myreader_desktop.py" %*
if errorlevel 1 pause
