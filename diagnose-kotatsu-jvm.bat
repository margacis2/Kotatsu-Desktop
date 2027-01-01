@echo off
setlocal EnableExtensions
title Kotatsu-Redo (Fork) JVM Diagnostic

set "REPORT=%~dp0kotatsu-diagnostic-report.txt"
if exist "%REPORT%" del /f /q "%REPORT%" >nul 2>&1

echo Running Kotatsu JVM diagnostics...
echo This will take about 10 seconds and save a report to:
echo   %REPORT%
echo.

(
  echo ==========================================================
  echo Kotatsu-Redo ^(Fork^) JVM Diagnostic Report
  echo Timestamp: %DATE% %TIME%
  echo ==========================================================
  echo.
  echo [SYSTEM INFO]
  ver
  echo PROCESSOR_ARCHITECTURE=%PROCESSOR_ARCHITECTURE%
  echo PROCESSOR_ARCHITEW6432=%PROCESSOR_ARCHITEW6432%
  echo USERNAME=%USERNAME%
  echo USERPROFILE=%USERPROFILE%
  echo TEMP=%TEMP%
  echo JAVA_HOME=%JAVA_HOME%
  echo.
  echo [WINDOWS EDITION & RAM]
  powershell -NoProfile -Command "$os = Get-CimInstance Win32_OperatingSystem; Write-Host ('OS: ' + $os.Caption + ' ' + $os.Version + ' | 64-bit=' + [Environment]::Is64BitOperatingSystem + ' | FreeRAM_MB=' + [math]::Round($os.FreePhysicalMemory/1024,0) + ' / TotalRAM_MB=' + [math]::Round($os.TotalVisibleMemorySize/1024,0))"
  echo.
  echo [VC++ REDIST x64]
  reg query "HKLM\SOFTWARE\Microsoft\VisualStudio\14.0\VC\Runtimes\x64" 2>&1
  echo.
  echo [INSTALL LOCATIONS CHECK]
) >> "%REPORT%"

set "FOUND_EXE="
for %%D in (
  "C:\Program Files\KotatsuRedoFork"
  "C:\Program Files\KotatsuDesktop"
  "C:\Program Files\Kotatsu-Redo (Fork)"
  "%LOCALAPPDATA%\KotatsuRedoFork"
  "%LOCALAPPDATA%\KotatsuDesktop"
) do (
  if exist "%%~D" (
    echo --- Found folder: %%~D --- >> "%REPORT%"
    for %%F in (
      "KotatsuDesktop.exe"
      "runtime\release"
      "runtime\bin\server\jvm.dll"
      "runtime\bin\jli.dll"
      "runtime\bin\java.dll"
      "runtime\bin\vcruntime140.dll"
      "runtime\bin\vcruntime140_1.dll"
      "runtime\bin\msvcp140.dll"
      "runtime\lib\modules"
      "app\KotatsuDesktop.cfg"
      "app\skiko-windows-x64.dll"
      "app\resources\splash.png"
    ) do (
      if exist "%%~D\%%~F" (
        for %%A in ("%%~D\%%~F") do echo   OK: %%~F  ^(%%~zA bytes, %%~tA^) >> "%REPORT%"
      ) else (
        echo   MISSING: %%~F >> "%REPORT%"
      )
    )
    if exist "%%~D\runtime\release" (
      echo   [runtime\release] >> "%REPORT%"
      type "%%~D\runtime\release" >> "%REPORT%" 2>&1
      echo. >> "%REPORT%"
    )
    if exist "%%~D\app\KotatsuDesktop.cfg" (
      echo   [KotatsuDesktop.cfg - last 12 lines] >> "%REPORT%"
      powershell -NoProfile -Command "Get-Content -LiteralPath '%%~D\app\KotatsuDesktop.cfg' | Select-Object -Last 12" >> "%REPORT%" 2>&1
      echo. >> "%REPORT%"
    )
    if exist "%%~D\KotatsuDesktop.exe" (
      if not defined FOUND_EXE set "FOUND_EXE=%%~D\KotatsuDesktop.exe"
    )
  )
)

if not defined FOUND_EXE (
  echo NO KotatsuDesktop.exe found in standard install folders! >> "%REPORT%"
  goto :LOGS
)

echo. >> "%REPORT%"
echo [LAUNCH TRACE: %FOUND_EXE%] >> "%REPORT%"
set "_JPACKAGE_LAUNCHER_TRACE=1"
powershell -NoProfile -Command "$psi = New-Object System.Diagnostics.ProcessStartInfo; $psi.FileName = '%FOUND_EXE%'; $psi.WorkingDirectory = (Split-Path '%FOUND_EXE%'); $psi.UseShellExecute = $false; $psi.RedirectStandardOutput = $true; $psi.RedirectStandardError = $true; $psi.EnvironmentVariables['_JPACKAGE_LAUNCHER_TRACE'] = '1'; $p = [System.Diagnostics.Process]::Start($psi); $done = $p.WaitForExit(8000); if (-not $done) { Write-Host ('STILL RUNNING after 8s, PID=' + $p.Id); Stop-Process -Id $p.Id -Force } else { Write-Host ('EXITED EARLY, ExitCode=' + $p.ExitCode) }; Write-Host '--- STDOUT ---'; Write-Host $p.StandardOutput.ReadToEnd(); Write-Host '--- STDERR ---'; Write-Host $p.StandardError.ReadToEnd()" >> "%REPORT%" 2>&1

:LOGS
echo. >> "%REPORT%"
echo [STARTUP LOGS] >> "%REPORT%"
for %%L in (
  "%USERPROFILE%\.kotatsu-desktop.fork\logs\startup.log"
  "%TEMP%\kotatsu-startup.log"
) do (
  if exist "%%~L" (
    echo --- %%~L --- >> "%REPORT%"
    type "%%~L" >> "%REPORT%" 2>&1
    echo. >> "%REPORT%"
  ) else (
    echo --- %%~L ^(not found^) --- >> "%REPORT%"
  )
)

echo [RECENT JVM CRASH LOGS hs_err_pid*.log] >> "%REPORT%"
dir /b /o-d "%USERPROFILE%\hs_err_pid*.log" "C:\Program Files\KotatsuRedoFork\hs_err_pid*.log" "%TEMP%\hs_err_pid*.log" >> "%REPORT%" 2>&1

echo. >> "%REPORT%"
echo [END OF REPORT] >> "%REPORT%"

echo Done! Opening report in Notepad...
start "" notepad.exe "%REPORT%"
pause
