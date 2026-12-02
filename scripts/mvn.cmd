@echo off
rem mvn.cmd - run scripts/mvn.ps1 without tripping the machine's script policy.
rem
rem Windows defaults to the Restricted execution policy, so a bare
rem   powershell -File scripts/mvn.ps1 test
rem fails with "cannot be loaded because running scripts is disabled on this
rem system". Passing -ExecutionPolicy Bypass applies to that one child process
rem only, so nothing on the machine is changed and no admin rights are needed.
rem
rem Usage (identical to mvn.ps1):
rem   scripts\mvn.cmd test
rem   scripts\mvn.cmd clean package -Dmaven.test.skip=true
rem   scripts\mvn.cmd spring-boot:run
rem
rem Pure ASCII on purpose: cmd.exe renders non-ASCII via the active code page.

setlocal

set "PS1=%~dp0mvn.ps1"
if not exist "%PS1%" (
    echo [FAIL] %PS1% not found 1>&2
    exit /b 1
)

where powershell.exe >nul 2>nul
if errorlevel 1 (
    echo [FAIL] powershell.exe not found on PATH 1>&2
    exit /b 1
)

powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%PS1%" %*
set "code=%ERRORLEVEL%"
exit /b %code%
