@echo off
rem Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
rem bench.cmd: the Windows twin of bench.sh, by ruling (S18 contract section 3; docs\WINDOWS.md): the bench stays a Linux wrapper until the
rem performance run after Release 3. It needs bash, nice, heavy.sh and a bench container, and its figures are judged on Linux only. No bench
rem figure is claimed for R3. On Windows, run single test classes with mvnw.cmd instead (docs\WINDOWS.md, "Build").
echo The bench runs on Linux only until the performance run after Release 3 (docs\WINDOWS.md); run single test classes with mvnw.cmd instead. 1>&2
exit /b 2
