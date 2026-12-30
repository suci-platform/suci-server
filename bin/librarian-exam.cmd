@echo off
rem Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
rem librarian-exam on Windows: the Librarian's Library Exam (librarian-v1). See bin/librarian-exam.sh. Not yet tested on Windows by us.
rem   bin\librarian-exam.cmd server <server url> <token file> <card uuid> <out folder>
rem   bin\librarian-exam.cmd local <model.gguf> <name> <out folder> [port]
rem   LLAMA_SERVER (required for local: the path of llama-server.exe), LLAMA_THREADS (default 12)
setlocal
if /i "%~1"=="server" goto server
if /i "%~1"=="local" goto local
:usage
echo usage: librarian-exam.cmd server ^<url^> ^<token file^> ^<card uuid^> ^<out^> ^| local ^<model.gguf^> ^<name^> ^<out^> [port] 1>&2
exit /b 2
:server
if "%~5"=="" goto usage
call "%~dp0suci-eval.cmd" exam run --server "%~2" --token-file "%~3" --exam librarian-v1 --card "%~4" --out "%~5"
exit /b %ERRORLEVEL%
:local
if "%~4"=="" goto usage
set "gguf=%~2"
set "name=%~3"
set "out=%~4"
set "port=%~5"
if "%port%"=="" set "port=18431"
if "%LLAMA_SERVER%"=="" (echo librarian-exam: set LLAMA_SERVER to the path of llama-server.exe 1>&2 & exit /b 2)
if "%LLAMA_THREADS%"=="" set "LLAMA_THREADS=12"
if not exist "%gguf%" (echo librarian-exam: no model file %gguf% 1>&2 & exit /b 2)
for /f "skip=1 tokens=* delims=" %%h in ('certutil -hashfile "%gguf%" SHA256') do if not defined sha set "sha=%%h"
set "sha=%sha: =%"
if not exist "%out%" mkdir "%out%"
powershell -NoProfile -Command "$p = Start-Process -FilePath $env:LLAMA_SERVER -ArgumentList '-m',$env:gguf,'--host','127.0.0.1','--port',$env:port,'-c','8192','-t',$env:LLAMA_THREADS,'-np','1','--temp','0' -RedirectStandardError (Join-Path $env:out 'llama-server.log') -PassThru -WindowStyle Hidden; $p.Id | Out-File -Encoding ascii (Join-Path $env:out 'llama-server.pid')"
set /p pid=<"%out%\llama-server.pid"
powershell -NoProfile -Command "for ($i = 0; $i -lt 300; $i++) { try { Invoke-WebRequest -UseBasicParsing ('http://127.0.0.1:' + $env:port + '/health') | Out-Null; exit 0 } catch { Start-Sleep 1 } }; exit 1"
if errorlevel 1 (echo librarian-exam: llama-server did not start; see %out%\llama-server.log 1>&2 & taskkill /PID %pid% /F >nul 2>&1 & exit /b 2)
call "%~dp0suci-eval.cmd" exam run --local --exam librarian-v1 --llm-url http://127.0.0.1:%port%/v1 --model "%name%" --model-sha256 %sha% --out "%out%" --key-file "%out%\exam-signing.key"
set "rc=%ERRORLEVEL%"
taskkill /PID %pid% /F >nul 2>&1
exit /b %rc%
