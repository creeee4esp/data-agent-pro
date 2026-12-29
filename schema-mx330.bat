@echo off
setlocal
title DataAgent - MX330 - Column Embedding Progress
chcp 65001 >nul
cd /d "%~dp0"
set "PYTHONUTF8=1"
set "PY=python"
if exist "D:\ancd\python.exe" set "PY=D:\ancd\python.exe"
"%PY%" -u tools\seed\schema_mx330.py %*
set "RC=%errorlevel%"
echo.
if not "%RC%"=="0" echo Schema embedding failed. See details above.
if /I not "%~1"=="--check" pause
exit /b %RC%
