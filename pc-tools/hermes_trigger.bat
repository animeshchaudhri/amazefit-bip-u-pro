@echo off
rem Watch -> PC voice trigger (local test for Hermes). Options: --record 12, --taps 6, --webhook http://...
"%~dp0.venv\Scripts\python.exe" "%~dp0watch_trigger.py" %*
pause
