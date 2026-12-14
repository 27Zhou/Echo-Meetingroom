@echo off
rem One-click test runner. Double-click in Explorer.
rem Requires: JDK 17+ (JAVA_HOME or PATH), project with pom.xml.
setlocal
cd /d "%~dp0"
echo.
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0run-tests.ps1" -Open
echo.
pause
