@echo off
rem Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
rem The R2 search run at 1M passages on Windows: the same run as search-bench-1m.sh (read it for what it measures and needs), through
rem mvnw.cmd, without heavy.sh or nice. Windows has no /proc, so who else used the machine is not known and every cell says so: run it
rem on a machine doing nothing else.
rem   set SUCI_TEST_MODELS_DIR=C:\path\to\suci-models
rem   suci-eval\bin\search-bench-1m.cmd
setlocal
if "%SUCI_TEST_MODELS_DIR%"=="" (echo search-bench-1m: set SUCI_TEST_MODELS_DIR to the suci-models folder. 1>&2 & exit /b 2)
if not exist "%SUCI_TEST_MODELS_DIR%\multilingual-e5-small\pieces.json" (echo search-bench-1m: %SUCI_TEST_MODELS_DIR% holds no multilingual-e5-small\pieces.json. 1>&2 & exit /b 2)
set "scratch=%SUCI_BENCH_SCRATCH%"
if "%scratch%"=="" set "scratch=%USERPROFILE%\suci-bench-scratch\s12-bench"
set "db=%SUCI_BENCH_DB_URL%"
if "%db%"=="" set "db=jdbc:postgresql://localhost:15499/postgres"
if "%BENCH_HEAP%"=="" set "BENCH_HEAP=16g"
if "%SUCI_TEST_DB_URL%"=="" set "SUCI_TEST_DB_URL=jdbc:postgresql://localhost:55432/postgres"
if "%SUCI_TEST_DB_USER%"=="" set "SUCI_TEST_DB_USER=postgres"
if "%SUCI_TEST_DB_PASSWORD%"=="" set "SUCI_TEST_DB_PASSWORD=t"
if not exist "%scratch%\build-tmp" mkdir "%scratch%\build-tmp"
set "JAVA_TOOL_OPTIONS=-Xmx%BENCH_HEAP% %JAVA_TOOL_OPTIONS%"
set "repo=%MAVEN_REPO%"
if "%repo%"=="" set "repo=%USERPROFILE%\suci-bench-scratch\lake-m2"
cd /d "%~dp0..\.."
call mvnw.cmd -q -o -Dmaven.repo.local="%repo%" -pl suci-app -am test -Dtest=SearchBenchRun -Dsurefire.failIfNoSpecifiedTests=false ^
  -Djava.io.tmpdir="%scratch%\build-tmp" -Dsuci.bench.args="--search --db-url %db% --stages 1000000 --clients 8 --queries 400 --asof-queries 60 --recall-queries 50 --sweep-queries 40 --profile 10 --profile-classes whole,30k,agent,10%%,deny-heavy --measure 1 --leakage 400 --e2e 1 --vectors real --models-dir %SUCI_TEST_MODELS_DIR% --scratch %scratch% --out %scratch%\search-bench-1m.json --minutes 720 --start-free-gb 45 --min-free-gb 15 --maintenance-mem 8GB --max-foreign-cores 1.0 --repeat-shared 2 --quiet-wait-seconds 300 %*"
if errorlevel 1 (echo search-bench-1m: the bench failed. 1>&2 & exit /b 1)
findstr /b "QUIET" "%scratch%\search-bench-1m.json.verdict" >nul 2>&1
if errorlevel 1 (echo search-bench-1m: the machine's load is not known on Windows, or the run shared it: see %scratch%\search-bench-1m.json.verdict 1>&2 & exit /b 3)
echo search-bench-1m: done: %scratch%\search-bench-1m.json
exit /b 0
