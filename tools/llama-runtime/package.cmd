@echo off
rem Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
rem package.cmd: the Windows twin of package.sh. Makes one runtime folder of suci-models from a llama.cpp build: llama-runtime.zip (flat: the
rem executable and its DLLs), runtime.json (each file inside with its size and SHA-256), LICENSE, THIRD-PARTY.txt and PROVENANCE.txt. pieces.json
rem is then written by bin\suci-model-cut.cmd (the line it prints). Uses PowerShell 5.1 or later, which Windows has. Nothing is downloaded.
rem   tools\llama-runtime\package.cmd <llama.cpp source> <build\bin> win-x64 <suci-models\runtime\llama-server-v1.2.0\win-x64> "<cmake line>" [not-portable reason]
setlocal
if "%~5"=="" (echo usage: package.cmd ^<llama.cpp source^> ^<build\bin^> ^<platform^> ^<out folder^> "^<cmake line^>" [not-portable reason] 1>&2 & exit /b 2)
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0package.ps1" -Source "%~1" -Bin "%~2" -Platform "%~3" -Out "%~4" -CmakeLine "%~5" -NotPortable "%~6"
exit /b %ERRORLEVEL%
