@echo off
chcp 65001 >nul
set PYTHONIOENCODING=utf-8
cd /d "%~dp0"
if not exist logs mkdir logs
echo.
echo  Starting Good-GYM (AI Fitness Assistant)
echo  Frame log: logs\situp.csv   (appended, one run_id per session)
echo  Close this window to stop the app.
echo.
".venv\Scripts\python.exe" run.py --frame-log "logs\situp.csv"
if errorlevel 1 (
  echo.
  echo Good-GYM exited with an error above. Press any key to close.
  pause >nul
)
