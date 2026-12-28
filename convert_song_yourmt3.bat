@echo off
setlocal
set "ROOT=%~dp0"
set "PY=%ROOT%.venv-yourmt3\Scripts\python.exe"
if not exist "%PY%" (
    echo [ERROR] YourMT3 venv not found: "%PY%"
    pause
    exit /b 1
)
set "PYTHONUTF8=1"
set "PYTHONIOENCODING=utf-8"
"%PY%" "%ROOT%converter\yourmt3_converter.py" %*
echo.
pause
