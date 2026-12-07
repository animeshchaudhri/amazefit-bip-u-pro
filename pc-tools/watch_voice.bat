@echo off
rem Watch mic -> PC (-> Hermes). Example: watch_voice.bat --webhook http://127.0.0.1:8765/watch --embed-audio
"%~dp0.venv\Scripts\python.exe" "%~dp0watch_voice.py" %*
pause
