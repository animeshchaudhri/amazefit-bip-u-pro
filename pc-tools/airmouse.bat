@echo off
rem Tilt air mouse for the Amazfit Bip U Pro. Extra options: --recal, --speed 1200, --no-click, --monitor
"%~dp0.venv\Scripts\python.exe" "%~dp0airmouse.py" %*
pause
