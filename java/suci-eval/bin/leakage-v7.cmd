@echo off
rem Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
rem Leakage v7 on Windows: the same run as leakage-v7.sh (read it for what it runs and needs), through mvnw.cmd, without heavy.sh.
rem   suci-eval\bin\leakage-v7.cmd [--gate] [result-folder]
rem --gate: every timing measurement at a one-minute load of 3 or less, and no probe may end SHARED (see leakage-v7.sh).
rem Exit status: 0 pass, 1 fail, 2 not run, 3 shared (repeat on a quieter machine), 4 void (the planted timing shift went undetected). The result is <result-folder>\leakage-v7.json
rem (default java\suci-app\target\leakage-v7). The status is read from leakage-v7.verdict beside it (one word) and from nothing else.
setlocal
cd /d "%~dp0..\.."
if "%~1"=="--gate" (set "SUCI_LEAKAGE_V7_GATE=true" & shift)
set "out=%~1"
if "%out%"=="" set "out=%CD%\suci-app\target\leakage-v7"
if not exist "%out%" mkdir "%out%"
del /q "%out%\part-*.json" "%out%\leakage-v7.json" "%out%\leakage-v7.md" "%out%\leakage-v7.verdict" 2>nul
set "SUCI_LEAKAGE_V7_DIR=%out%"
if "%SUCI_TEST_DB_URL%"=="" set "SUCI_TEST_DB_URL=jdbc:postgresql://localhost:55432/postgres"
if "%SUCI_TEST_DB_USER%"=="" set "SUCI_TEST_DB_USER=postgres"
if "%SUCI_TEST_DB_PASSWORD%"=="" set "SUCI_TEST_DB_PASSWORD=t"
if "%SUCI_TEST_RELAY_DB_URL%"=="" set "SUCI_TEST_RELAY_DB_URL=jdbc:postgresql://127.0.0.1:55433/postgres"
set "repo=%MAVEN_REPO%"
if "%repo%"=="" set "repo=%USERPROFILE%\suci-bench-scratch\lake-m2"
set "tmp=%CD%\build-tmp-leakage-v7"
if not exist "%tmp%" mkdir "%tmp%"
call mvnw.cmd -q -o -Dmaven.repo.local="%repo%" -Djava.io.tmpdir="%tmp%" -Dspring.test.context.cache.maxSize=4 -pl suci-app -am test ^
  -Dtest=LeakageV7* -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.test.failure.ignore=true
rmdir /s /q "%tmp%" 2>nul
if not exist "%out%\leakage-v7.verdict" (echo leakage-v7: no result was written to %out%: the run did not start. 1>&2 & exit /b 2)
if not exist "%out%\leakage-v7.json" (echo leakage-v7: no result was written to %out%: the run did not start. 1>&2 & exit /b 2)
type "%out%\leakage-v7.md"
set "verdict="
set /p verdict=<"%out%\leakage-v7.verdict"
if "%verdict%"=="PASS" (echo leakage-v7: pass: %out%\leakage-v7.json & exit /b 0)
if "%verdict%"=="SHARED" (echo leakage-v7: the machine was too loaded to judge every timing probe; repeat the run on a quieter machine. 1>&2 & exit /b 3)
if "%verdict%"=="VOID" (echo leakage-v7: void, not a pass: the machine was too loaded to detect even the planted timing shift. 1>&2 & exit /b 4)
if "%verdict%"=="NOTRUN" (echo leakage-v7: not run: no family wrote a part. 1>&2 & exit /b 2)
echo leakage-v7: fail: %out%\leakage-v7.json 1>&2
exit /b 1
