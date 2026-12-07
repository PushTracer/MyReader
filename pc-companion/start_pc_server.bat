@echo off
setlocal
chcp 65001 >nul
echo Starting MyReader PC Companion...
python -B "%~dp0myreader_pc_server.py" %*
if errorlevel 1 pause
