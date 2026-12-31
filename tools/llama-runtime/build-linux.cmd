@echo off
rem Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
rem build-linux.cmd: the Windows twin of build-linux.sh. Builds the Linux llama-server in the manylinux_2_28 image (Dockerfile.linux) with
rem Docker Desktop and no network, refuses a binary that needs a glibc newer than 2.28, and packages the runtime folder with package.cmd.
rem   tools\llama-runtime\build-linux.cmd <llama.cpp at the pinned commit> <linux-x64|linux-aarch64> <image@sha256:digest> <suci-models>
rem Nothing is downloaded by this script beyond the pinned image Docker already holds.
setlocal EnableDelayedExpansion
if "%~4"=="" (echo usage: build-linux.cmd ^<llama.cpp^> ^<linux-x64^|linux-aarch64^> ^<image@sha256:digest^> ^<suci-models^> 1>&2 & exit /b 2)
set "src=%~f1"
set "platform=%~2"
set "image=%~3"
set "models=%~f4"
set "here=%~dp0"
for /f %%c in ('git -C "%src%" rev-parse HEAD') do set "commit=%%c"
if not "%commit%"=="7b923e60af99239b876f33c192b736623ab573cf" (echo build-linux.cmd: llama.cpp is not at the pinned commit 1>&2 & exit /b 1)
set "out=%here%out\%platform%"
if exist "%out%" rmdir /s /q "%out%"
docker build --network=none -f "%here%Dockerfile.linux" --build-arg BASE="%image%" -o "%out%" "%src%" || exit /b 1
set /p floor=<"%out%\glibc-floor.txt"
del "%out%\glibc-floor.txt"
set "ok=0"
for /f "tokens=2 delims=." %%m in ("%floor%") do if %%m LEQ 28 set "ok=1"
if "%ok%"=="0" (echo build-linux.cmd: the binaries need %floor%, newer than glibc 2.28 1>&2 & exit /b 1)
for /f "tokens=*" %%l in ('findstr /b /c:"RUN cmake " "%here%Dockerfile.linux"') do set "line=%%l"
set "line=!line:RUN cmake =cmake !"
call "%here%package.cmd" "%src%" "%out%" %platform% "%models%\runtime\llama-server-v1.2.0\%platform%" "!line! (in %image%; glibc floor %floor%)"
exit /b %ERRORLEVEL%
