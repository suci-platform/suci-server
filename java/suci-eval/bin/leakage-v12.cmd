@echo off
rem Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
rem Leakage v12 on Windows: the same run as leakage-v12.sh (read it for what it runs and needs), through mvnw.cmd, without heavy.sh.
rem   suci-eval\bin\leakage-v12.cmd [--gate] [result-folder]
rem v11's classes and the pilot family into one result, <result-folder>\leakage-v12.json (default java\suci-app\target\leakage-v12), v11's own
rem result in <result-folder>\v11. Exit status: 0 pass, 1 fail, 2 not run, 3 shared, 4 void, read from leakage-v12.verdict (one word) only.
rem The correctness cases (S17CorrectnessServerTest, HoldRaceTest, DestroyKillTest) run after it into correctness.result.
setlocal
cd /d "%~dp0..\.."
if "%~1"=="--gate" (set "SUCI_LEAKAGE_V11_GATE=true" & shift)
set "out=%~1"
if "%out%"=="" set "out=%CD%\suci-app\target\leakage-v12"
if not exist "%out%\v11" mkdir "%out%\v11"
del /q "%out%\part-*.json" "%out%\leakage-v12.json" "%out%\leakage-v12.md" "%out%\leakage-v12.verdict" 2>nul
del /q "%out%\v11\part-*.json" "%out%\v11\leakage-v11.json" "%out%\v11\leakage-v11.md" "%out%\v11\leakage-v11.verdict" 2>nul
set "SUCI_LEAKAGE_V12_DIR=%out%"
set "SUCI_LEAKAGE_V11_DIR=%out%\v11"
if "%SUCI_LEAKAGE_V12_LIMITS%"=="" if exist "%CD%\..\docs\LIMITS.md" set "SUCI_LEAKAGE_V12_LIMITS=%CD%\..\docs\LIMITS.md"
if "%SUCI_LEAKAGE_V11_LIMITS%"=="" if exist "%CD%\..\docs\LIMITS.md" set "SUCI_LEAKAGE_V11_LIMITS=%CD%\..\docs\LIMITS.md"
if "%SUCI_TEST_DB_URL%"=="" set "SUCI_TEST_DB_URL=jdbc:postgresql://localhost:55432/postgres"
if "%SUCI_TEST_DB_USER%"=="" set "SUCI_TEST_DB_USER=postgres"
if "%SUCI_TEST_DB_PASSWORD%"=="" set "SUCI_TEST_DB_PASSWORD=t"
set "repo=%MAVEN_REPO%"
if "%repo%"=="" set "repo=%USERPROFILE%\suci-bench-scratch\lake-m2"
set "tmp=%USERPROFILE%\suci-bench-scratch\tmp\leakage-v12"
if not exist "%tmp%" mkdir "%tmp%"
call mvnw.cmd -q -o -Dmaven.repo.local="%repo%" -Djava.io.tmpdir="%tmp%" -Dspring.test.context.cache.maxSize=4 -pl suci-app -am test ^
  -Dtest=LeakageV11*,V11TimingTest,LeakageV12* -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.test.failure.ignore=true
del /q "%out%\correctness.result" 2>nul
call mvnw.cmd -q -o -Dmaven.repo.local="%repo%" -Djava.io.tmpdir="%tmp%" -pl suci-app,suci-records -am test ^
  -Dtest=S17CorrectnessServerTest,HoldRaceTest,DestroyKillTest -Dsurefire.failIfNoSpecifiedTests=false
if errorlevel 1 (set "correct=FAIL") else (set "correct=PASS")
>"%out%\correctness.result" echo %correct%
echo leakage-v12: correctness cases (S17CorrectnessServerTest, HoldRaceTest, DestroyKillTest): %correct%
rmdir /s /q "%tmp%" 2>nul
if not exist "%out%\leakage-v12.verdict" (echo leakage-v12: no result was written to %out%: the run did not start. 1>&2 & exit /b 2)
if not exist "%out%\leakage-v12.json" (echo leakage-v12: no result was written to %out%: the run did not start. 1>&2 & exit /b 2)
type "%out%\leakage-v12.md"
set "verdict="
set /p verdict=<"%out%\leakage-v12.verdict"
if "%verdict%"=="PASS" if not "%correct%"=="PASS" (echo leakage-v12: the verdict is PASS, but the correctness cases failed. 1>&2 & exit /b 1)
if "%verdict%"=="PASS" (echo leakage-v12: pass: %out%\leakage-v12.json & exit /b 0)
if "%verdict%"=="SHARED" (echo leakage-v12: the machine was too loaded to judge every timing probe; repeat the run on a quieter machine. 1>&2 & exit /b 3)
if "%verdict%"=="VOID" (echo leakage-v12: void, not a pass: the planted shift of twice the gate went unseen, or a one-sided SHARED probe has no LIMITS line. 1>&2 & exit /b 4)
if "%verdict%"=="NOTRUN" (echo leakage-v12: not run: no family wrote a part. 1>&2 & exit /b 2)
echo leakage-v12: fail: %out%\leakage-v12.json 1>&2
exit /b 1
