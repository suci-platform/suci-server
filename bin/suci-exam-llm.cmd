@echo off
rem Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
rem suci-exam-llm on Windows: the Tier 3 Library Exam on one local GGUF model (see bin/suci-exam-llm). Starts llama-server.exe, waits
rem for it, runs bin\suci-eval.cmd exam run --local, and stops the server it started.
rem   bin\suci-exam-llm.cmd <model.gguf> <name> <out folder> [port]
rem   LLAMA_SERVER (required: the path of llama-server.exe), LLAMA_THREADS (default 12)
setlocal
if "%~3"=="" (echo usage: suci-exam-llm.cmd ^<model.gguf^> ^<name^> ^<out folder^> [port] 1>&2 & exit /b 2)
set "gguf=%~1"
set "name=%~2"
set "out=%~3"
set "port=%~4"
if "%port%"=="" set "port=18431"
if "%LLAMA_SERVER%"=="" (echo suci-exam-llm: set LLAMA_SERVER to the path of llama-server.exe 1>&2 & exit /b 2)
if "%LLAMA_THREADS%"=="" set "LLAMA_THREADS=12"
if not exist "%gguf%" (echo suci-exam-llm: no model file %gguf% 1>&2 & exit /b 2)
for /f "skip=1 tokens=* delims=" %%h in ('certutil -hashfile "%gguf%" SHA256') do if not defined sha set "sha=%%h"
set "sha=%sha: =%"
if not exist "%out%" mkdir "%out%"
powershell -NoProfile -Command "$p = Start-Process -FilePath $env:LLAMA_SERVER -ArgumentList '-m',$env:gguf,'--host','127.0.0.1','--port',$env:port,'-c','8192','-t',$env:LLAMA_THREADS,'-np','1','--temp','0' -RedirectStandardError (Join-Path $env:out 'llama-server.log') -PassThru -WindowStyle Hidden; $p.Id | Out-File -Encoding ascii (Join-Path $env:out 'llama-server.pid')"
set /p pid=<"%out%\llama-server.pid"
powershell -NoProfile -Command "for ($i = 0; $i -lt 300; $i++) { try { Invoke-WebRequest -UseBasicParsing ('http://127.0.0.1:' + $env:port + '/health') | Out-Null; exit 0 } catch { Start-Sleep 1 } }; exit 1"
if errorlevel 1 (echo suci-exam-llm: llama-server did not start; see %out%\llama-server.log 1>&2 & taskkill /PID %pid% /F >nul 2>&1 & exit /b 2)
call "%~dp0suci-eval.cmd" exam run --local --exam t3-quantities --llm-url http://127.0.0.1:%port%/v1 --model "%name%" --model-sha256 %sha% --out "%out%" --key-file "%out%\exam-signing.key"
set "rc=%ERRORLEVEL%"
taskkill /PID %pid% /F >nul 2>&1
exit /b %rc%
