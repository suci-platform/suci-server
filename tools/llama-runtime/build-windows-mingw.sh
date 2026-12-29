#!/bin/sh
# Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
# build-windows-mingw.sh <llama.cpp at the pinned commit> <llvm-mingw folder> <suci-models>: llama-server.exe for win-x64, cross-built on this
# Linux machine with llvm-mingw (an approved download, README.md), the C and C++ runtimes linked statically and OpenMP off, so no redistributable
# is needed on Windows. The owner's MSVC build (build-windows.cmd) replaces it as a new runtime folder when there is one.
set -eu
[ $# -eq 3 ] || { echo "usage: build-windows-mingw.sh <llama.cpp> <llvm-mingw folder> <suci-models>" >&2; exit 2; }
src=$(cd "$1" && pwd); tc=$(cd "$2" && pwd); models=$(cd "$3" && pwd)
here=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
[ "$(git -C "$src" rev-parse HEAD)" = 7b923e60af99239b876f33c192b736623ab573cf ] || { echo "build-windows-mingw.sh: llama.cpp is not at the pinned commit" >&2; exit 1; }
build="$here/out/build-win-x64"; rm -rf "$build"
line="cmake -S <llama.cpp> -B <build> -DCMAKE_SYSTEM_NAME=Windows -DCMAKE_SYSTEM_PROCESSOR=x86_64 -DCMAKE_C_COMPILER=x86_64-w64-mingw32-clang -DCMAKE_CXX_COMPILER=x86_64-w64-mingw32-clang++ -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=ON -DGGML_BACKEND_DL=ON -DGGML_NATIVE=OFF -DGGML_CPU_ALL_VARIANTS=ON -DGGML_OPENMP=OFF -DLLAMA_CURL=OFF -DLLAMA_OPENSSL=OFF -DLLAMA_BUILD_UI=OFF -DLLAMA_USE_PREBUILT_UI=OFF -DLLAMA_CONNECT=OFF -DLLAMA_BUILD_TESTS=OFF -DLLAMA_BUILD_EXAMPLES=OFF -DCMAKE_EXE_LINKER_FLAGS=-static -DCMAKE_SHARED_LINKER_FLAGS=-static-libstdc++"
PATH="$tc/bin:$PATH" cmake -S "$src" -B "$build" -DCMAKE_SYSTEM_NAME=Windows -DCMAKE_SYSTEM_PROCESSOR=x86_64 \
  -DCMAKE_C_COMPILER=x86_64-w64-mingw32-clang -DCMAKE_CXX_COMPILER=x86_64-w64-mingw32-clang++ -DCMAKE_BUILD_TYPE=Release \
  -DBUILD_SHARED_LIBS=ON -DGGML_BACKEND_DL=ON -DGGML_NATIVE=OFF -DGGML_CPU_ALL_VARIANTS=ON -DGGML_OPENMP=OFF \
  -DLLAMA_CURL=OFF -DLLAMA_OPENSSL=OFF -DLLAMA_BUILD_UI=OFF -DLLAMA_USE_PREBUILT_UI=OFF -DLLAMA_CONNECT=OFF \
  -DLLAMA_BUILD_TESTS=OFF -DLLAMA_BUILD_EXAMPLES=OFF -DCMAKE_EXE_LINKER_FLAGS=-static -DCMAKE_SHARED_LINKER_FLAGS=-static-libstdc++
PATH="$tc/bin:$PATH" cmake --build "$build" --target llama-server -j"$(nproc)"
# the MinGW runtime DLLs, if any were not linked statically, go beside the executable
for d in libc++.dll libunwind.dll libwinpthread-1.dll; do [ -f "$tc/x86_64-w64-mingw32/bin/$d" ] && cp "$tc/x86_64-w64-mingw32/bin/$d" "$build/bin/" || true; done
"$here/package.sh" "$src" "$build/bin" win-x64 "$models/runtime/llama-server-v1.2.0/win-x64" "$line (llvm-mingw $(basename "$tc"))"
