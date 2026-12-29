@echo off
rem Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
rem build-windows.cmd <llama.cpp at the pinned commit> <suci-models>: llama-server.exe for win-x64 with MSVC (Visual Studio 2022 Build Tools,
rem "Desktop development with C++", on the owner's Windows machine; run from "x64 Native Tools Command Prompt"). CPU only, run-time CPU dispatch,
rem the C runtime linked statically (/MT) and OpenMP off, so no Visual C++ redistributable is needed; no curl, no OpenSSL, no web UI.
rem Then package the folder with package.cmd. Nothing is downloaded by this script.
setlocal
if "%~2"=="" (echo usage: build-windows.cmd ^<llama.cpp^> ^<suci-models^> 1>&2 & exit /b 2)
set "src=%~1"
set "models=%~2"
for /f %%c in ('git -C "%src%" rev-parse HEAD') do set "commit=%%c"
if not "%commit%"=="7b923e60af99239b876f33c192b736623ab573cf" (echo build-windows.cmd: llama.cpp is not at the pinned commit 1>&2 & exit /b 1)
set "CMAKE_LINE=cmake -S . -B build-win -G Ninja -DCMAKE_BUILD_TYPE=Release -DCMAKE_MSVC_RUNTIME_LIBRARY=MultiThreaded -DBUILD_SHARED_LIBS=ON -DGGML_BACKEND_DL=ON -DGGML_NATIVE=OFF -DGGML_CPU_ALL_VARIANTS=ON -DGGML_OPENMP=OFF -DLLAMA_CURL=OFF -DLLAMA_OPENSSL=OFF -DLLAMA_BUILD_UI=OFF -DLLAMA_USE_PREBUILT_UI=OFF -DLLAMA_CONNECT=OFF -DLLAMA_BUILD_TESTS=OFF -DLLAMA_BUILD_EXAMPLES=OFF -DLLAMA_BUILD_TOOLS=ON -DLLAMA_BUILD_SERVER=ON"
pushd "%src%" || exit /b 1
%CMAKE_LINE% || (popd & exit /b 1)
cmake --build build-win --target llama-server || (popd & exit /b 1)
popd
call "%~dp0package.cmd" "%src%" "%src%\build-win\bin" win-x64 "%models%\runtime\llama-server-v1.2.0\win-x64" "%CMAKE_LINE% (MSVC)"
exit /b %ERRORLEVEL%
