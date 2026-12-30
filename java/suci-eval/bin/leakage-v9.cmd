@echo off
rem Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
rem Leakage v9 on Windows: the same run as leakage-v9.sh (read it for what it runs and needs), through mvnw.cmd, without heavy.sh.
rem   suci-eval\bin\leakage-v9.cmd [--gate] [result-folder]
rem --gate: every timing measurement at a one-minute load of 3 or less, no probe may end SHARED, and the load must be readable (see leakage-v9.sh).
rem Exit status: 0 pass, 1 fail, 2 not run, 3 shared (repeat on a quieter machine), 4 void (the planted shift of twice the gate went unseen, or a
rem one-sided SHARED probe has no LIMITS line). The result is <result-folder>\leakage-v9.json (default java\suci-app\target\leakage-v9). The status
rem is read from leakage-v9.verdict beside it (one word) and from nothing else.
setlocal
cd /d "%~dp0..\.."
if "%~1"=="--gate" (set "SUCI_LEAKAGE_V9_GATE=true" & shift)
set "out=%~1"
if "%out%"=="" set "out=%CD%\suci-app\target\leakage-v9"
if not exist "%out%" mkdir "%out%"
del /q "%out%\part-*.json" "%out%\leakage-v9.json" "%out%\leakage-v9.md" "%out%\leakage-v9.verdict" 2>nul
set "SUCI_LEAKAGE_V9_DIR=%out%"
if "%SUCI_LEAKAGE_V9_LIMITS%"=="" if exist "%CD%\..\docs\LIMITS.md" set "SUCI_LEAKAGE_V9_LIMITS=%CD%\..\docs\LIMITS.md"
if "%SUCI_TEST_DB_URL%"=="" set "SUCI_TEST_DB_URL=jdbc:postgresql://localhost:55432/postgres"
if "%SUCI_TEST_DB_USER%"=="" set "SUCI_TEST_DB_USER=postgres"
if "%SUCI_TEST_DB_PASSWORD%"=="" set "SUCI_TEST_DB_PASSWORD=t"
set "repo=%MAVEN_REPO%"
if "%repo%"=="" set "repo=%USERPROFILE%\suci-bench-scratch\lake-m2"
set "tmp=%USERPROFILE%\suci-bench-scratch\tmp\leakage-v9"
if not exist "%tmp%" mkdir "%tmp%"
call mvnw.cmd -q -o -Dmaven.repo.local="%repo%" -Djava.io.tmpdir="%tmp%" -Dspring.test.context.cache.maxSize=4 -pl suci-app -am test ^
  -Dtest=LeakageV9*,V9TimingTest -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.test.failure.ignore=true
rmdir /s /q "%tmp%" 2>nul
if not exist "%out%\leakage-v9.verdict" (echo leakage-v9: no result was written to %out%: the run did not start. 1>&2 & exit /b 2)
if not exist "%out%\leakage-v9.json" (echo leakage-v9: no result was written to %out%: the run did not start. 1>&2 & exit /b 2)
type "%out%\leakage-v9.md"
set "verdict="
set /p verdict=<"%out%\leakage-v9.verdict"
if "%verdict%"=="PASS" (echo leakage-v9: pass: %out%\leakage-v9.json & exit /b 0)
if "%verdict%"=="SHARED" (echo leakage-v9: the machine was too loaded to judge every timing probe; repeat the run on a quieter machine. 1>&2 & exit /b 3)
if "%verdict%"=="VOID" (echo leakage-v9: void, not a pass: the planted shift of twice the gate went unseen, or a one-sided SHARED probe has no LIMITS line. 1>&2 & exit /b 4)
if "%verdict%"=="NOTRUN" (echo leakage-v9: not run: no family wrote a part. 1>&2 & exit /b 2)
echo leakage-v9: fail: %out%\leakage-v9.json 1>&2
exit /b 1
