@echo off
setlocal
chcp 65001 >nul
echo Starting MyReader Desktop...
python -B "%~dp0myreader_pc_server.py" --app %*
if errorlevel 1 pause
