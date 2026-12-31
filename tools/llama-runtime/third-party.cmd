@echo off
rem Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
rem third-party.cmd: the Windows twin of third-party.sh. Prints the licences of the code compiled into llama-server at the pinned commit, for
rem THIRD-PARTY.txt and NOTICE. package.cmd writes THIRD-PARTY.txt itself (package.ps1); this prints the same text for review.
rem   tools\llama-runtime\third-party.cmd <llama.cpp source> > THIRD-PARTY.txt
setlocal
if "%~1"=="" (echo usage: third-party.cmd ^<llama.cpp source^> 1>&2 & exit /b 2)
powershell -NoProfile -ExecutionPolicy Bypass -Command ^
  "$src = '%~f1'; $commit = (git -C $src rev-parse HEAD);" ^
  "function Sep($t) { ''; '-' * 132; $t; '' };" ^
  "\"Third-party licences of llama.cpp's llama-server as Suci ships it (commit $commit).\";" ^
  "'Linked from the system at run time and not shipped: the C and C++ runtimes of the build image (glibc; libstdc++ and libgcc where not linked statically).';" ^
  "Sep 'llama.cpp and ggml (MIT)'; Get-Content -Raw (Join-Path $src 'LICENSE');" ^
  "Sep 'nlohmann/json (MIT), vendor/nlohmann'; Get-Content -Raw (Join-Path $src 'licenses/LICENSE-jsonhpp');" ^
  "Sep 'cpp-httplib (MIT), vendor/cpp-httplib'; Get-Content -Raw (Join-Path $src 'vendor/cpp-httplib/LICENSE');" ^
  "Sep 'Wuffs (Apache-2.0 or MIT), vendor/wuffs'; Get-Content -Raw (Join-Path $src 'vendor/wuffs/LICENSE');" ^
  "Get-ChildItem -Directory (Join-Path $src 'vendor/hash') | ForEach-Object { $d = $_; Get-ChildItem -File $d.FullName -Filter 'LICENSE*' | ForEach-Object { Sep \"$($d.Name) (vendor/hash/$($d.Name))\"; Get-Content -Raw $_.FullName } };" ^
  "Sep 'miniaudio (public domain or MIT No Attribution), vendor/miniaudio: licence text from the header';" ^
  "$m = Get-Content (Join-Path $src 'vendor/miniaudio/miniaudio.h'); $i = [array]::IndexOf($m, ($m | Where-Object { $_ -like 'This software is available as a choice of the following licenses*' } | Select-Object -First 1)); if ($i -ge 0) { $m[$i..([Math]::Min($i + 79, $m.Length - 1))] | ForEach-Object { $_; if ($_ -eq '*/') { break } } };" ^
  "Sep 'subprocess.h (The Unlicense), vendor/sheredom: licence text from the header'; Get-Content (Join-Path $src 'vendor/sheredom/subprocess.h') -TotalCount 32"
exit /b %ERRORLEVEL%
