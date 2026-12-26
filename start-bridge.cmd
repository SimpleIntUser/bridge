@echo off
python -X utf8 "%~dp0pc-bridge\server.py" %*
if errorlevel 1 pause
