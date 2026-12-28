@echo off
setlocal
set "ROOT=%~dp0"
set "PYTHONUTF8=1"
set "PYTHONIOENCODING=utf-8"
py -3.11 --version >nul 2>&1
if %errorlevel%==0 (
    py -3.11 "%ROOT%converter\setup_wizard.py" %*
    goto :done
)
python --version >nul 2>&1
if %errorlevel%==0 (
    python "%ROOT%converter\setup_wizard.py" %*
    goto :done
)
echo [ERROR] Python 3.11 not found.
echo Please install Python 3.11 (with "Add Python to PATH") from:
echo https://www.python.org/downloads/release/python-3119/
echo.
:done
echo.
pause
