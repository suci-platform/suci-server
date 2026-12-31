@echo off
rem Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
rem build-windows-mingw.cmd: the Windows twin of build-windows-mingw.sh. llama-server.exe for win-x64 with llvm-mingw (its Windows-hosted
rem release, an approved download, README.md), the C and C++ runtimes linked statically and OpenMP off, so no redistributable is needed.
rem On a Windows machine the MSVC build (build-windows.cmd) is the one to prefer; this one gives the same flags as the Linux cross-build.
rem   tools\llama-runtime\build-windows-mingw.cmd <llama.cpp at the pinned commit> <llvm-mingw folder> <suci-models>
setlocal
if "%~3"=="" (echo usage: build-windows-mingw.cmd ^<llama.cpp^> ^<llvm-mingw folder^> ^<suci-models^> 1>&2 & exit /b 2)
set "src=%~f1"
set "tc=%~f2"
set "models=%~f3"
set "here=%~dp0"
for /f %%c in ('git -C "%src%" rev-parse HEAD') do set "commit=%%c"
if not "%commit%"=="7b923e60af99239b876f33c192b736623ab573cf" (echo build-windows-mingw.cmd: llama.cpp is not at the pinned commit 1>&2 & exit /b 1)
set "build=%here%out\build-win-x64"
if exist "%build%" rmdir /s /q "%build%"
set "line=cmake -S <llama.cpp> -B <build> -DCMAKE_C_COMPILER=x86_64-w64-mingw32-clang -DCMAKE_CXX_COMPILER=x86_64-w64-mingw32-clang++ -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=ON -DGGML_BACKEND_DL=ON -DGGML_NATIVE=OFF -DGGML_CPU_ALL_VARIANTS=ON -DGGML_OPENMP=OFF -DLLAMA_CURL=OFF -DLLAMA_OPENSSL=OFF -DLLAMA_BUILD_UI=OFF -DLLAMA_USE_PREBUILT_UI=OFF -DLLAMA_CONNECT=OFF -DLLAMA_BUILD_TESTS=OFF -DLLAMA_BUILD_EXAMPLES=OFF -DCMAKE_EXE_LINKER_FLAGS=-static -DCMAKE_SHARED_LINKER_FLAGS=-static-libstdc++"
set "PATH=%tc%\bin;%PATH%"
cmake -S "%src%" -B "%build%" -G Ninja -DCMAKE_C_COMPILER=x86_64-w64-mingw32-clang -DCMAKE_CXX_COMPILER=x86_64-w64-mingw32-clang++ ^
  -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=ON -DGGML_BACKEND_DL=ON -DGGML_NATIVE=OFF -DGGML_CPU_ALL_VARIANTS=ON -DGGML_OPENMP=OFF ^
  -DLLAMA_CURL=OFF -DLLAMA_OPENSSL=OFF -DLLAMA_BUILD_UI=OFF -DLLAMA_USE_PREBUILT_UI=OFF -DLLAMA_CONNECT=OFF ^
  -DLLAMA_BUILD_TESTS=OFF -DLLAMA_BUILD_EXAMPLES=OFF -DCMAKE_EXE_LINKER_FLAGS=-static -DCMAKE_SHARED_LINKER_FLAGS=-static-libstdc++ || exit /b 1
cmake --build "%build%" --target llama-server -j %NUMBER_OF_PROCESSORS% || exit /b 1
rem the MinGW runtime DLLs, if any were not linked statically, go beside the executable
for %%d in (libc++.dll libunwind.dll libwinpthread-1.dll) do if exist "%tc%\x86_64-w64-mingw32\bin\%%d" copy /y "%tc%\x86_64-w64-mingw32\bin\%%d" "%build%\bin\" >nul
for %%I in ("%tc%") do set "tcname=%%~nxI"
call "%here%package.cmd" "%src%" "%build%\bin" win-x64 "%models%\runtime\llama-server-v1.2.0\win-x64" "%line% (llvm-mingw %tcname%)"
exit /b %ERRORLEVEL%
