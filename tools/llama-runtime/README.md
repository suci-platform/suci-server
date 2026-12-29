# llama-runtime: building the bundled model's llama-server

The bundled language model (S13; design `suchi-docs/design/Bundled_LLM.md` §3) runs llama.cpp's `llama-server` v1.2.0, commit
`7b923e60af99239b876f33c192b736623ab573cf`, as a child process. Each platform's build is one folder of `suci-models`:

```
suci-models/runtime/llama-server-v1.2.0/<platform>/
  llama-runtime.zip   the executable and its libraries, flat
  runtime.json        every file in the zip with its size and SHA-256 (the server checks each one after unpacking)
  LICENSE  THIRD-PARTY.txt  PROVENANCE.txt (the exact CMake line)
  pieces.json         written by bin/suci-model-cut; suci-server pins it in models/runtime/llama-server-v1.2.0/<platform>/pieces.json
```

Build options on every platform: CPU only, run-time CPU dispatch (`GGML_BACKEND_DL`, `GGML_CPU_ALL_VARIANTS`), no curl, no OpenSSL, no web UI
(`LLAMA_BUILD_UI=OFF`, and `LLAMA_USE_PREBUILT_UI=OFF`, which would otherwise download the UI during the build), no OpenMP, runtimes linked
statically. Every script refuses a llama.cpp checkout at another commit. None of them downloads anything; the toolchains below are fetched once,
by hand, after the owner's approval.

| Platform | Script | Toolchain to fetch (owner-approved) | State |
|---|---|---|---|
| linux-x64 | `build-linux.sh <llama.cpp> linux-x64 <image@digest> <suci-models>` | Docker image `quay.io/pypa/manylinux_2_28_x86_64`, pinned by its `sha256` digest (glibc 2.28, GCC toolset, CMake) | to build; the folder in suci-models today is a stopgap (below) |
| linux-aarch64 | `build-linux.sh <llama.cpp> linux-aarch64 <image@digest> <suci-models>` | `quay.io/pypa/manylinux_2_28_aarch64` by digest, and either an arm64 host or `qemu-user-static` with binfmt on this one | to build (first on S13's cut line) |
| win-x64 | `build-windows.cmd <llama.cpp> <suci-models>` on the owner's Windows machine | Visual Studio 2022 Build Tools, "Desktop development with C++" (MSVC, CMake, Ninja) | to build (preferred) |
| win-x64 | `build-windows-mingw.sh <llama.cpp> <llvm-mingw> <suci-models>` here | llvm-mingw release `llvm-mingw-<date>-ucrt-ubuntu-<ver>-x86_64.tar.xz`, pinned by SHA-256 | to build (if MSVC is not available) |

After a build, `package.sh` (or `package.cmd` on Windows) has written the folder; it prints the `bin/suci-model-cut` line that writes
`pieces.json`. Then: `bin/suci-model-cut --verify <folder>`, copy the folder's `pieces.json` to suci-server's
`models/runtime/llama-server-v1.2.0/<platform>/pieces.json`, and commit both.

**The linux-x64 folder in suci-models today is not portable.** It was packaged from the owner's benchmark build of 2026-12-21 on Ubuntu
(glibc 2.43; shared system libstdc++, OpenSSL and libgomp; built with OpenSSL, OpenMP and the web UI). It starts on this machine and machines
like it, not on RHEL 8 or 9, and not in the eclipse-temurin image. `runtime.json` says `"portable" : false` and the server records it in each start's
audit detail. It is for tests until the manylinux build replaces it; it should not be pushed to suci-models as the linux-x64 release.

Windows in a bank: AppLocker or WDAC may refuse an unsigned `llama-server.exe` started from a data folder. Until Sūci has a code-signing
certificate, allow the file by its SHA-256 (in `runtime.json`) and unpack it under the program folder, named by `suci.llm.bundled.runtime-dir`.
