@echo off
setlocal

rem Stop instance: stop.bat [instance] [--force]; logic lives in the launcher's stop command
rem (single cross-platform implementation). Keep this file ASCII-only: cmd.exe parses batch
rem in the OEM codepage (GBK on zh-CN Windows); UTF-8 Chinese comments can break parsing.

if "%qingzhou_home%"=="" (
    for %%a in ("%~dp0..\..") do set qingzhou_home=%%~fa
)

java -jar "%qingzhou_home%\bin\qingzhou-launcher.jar" stop %*