@echo off
rem Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
rem The S14 bench on Windows: the same run as s14-bench.sh (read it for what it measures, needs and writes), through mvnw.cmd, without
rem heavy.sh. Not yet tested on Windows by us. The result folder is %SUCI_BENCH_SCRATCH%\result; options are passed to the run.
rem   suci-eval\bin\s14-bench.cmd --phases latency,replay
setlocal
set "javadir=%~dp0..\.."
for %%I in ("%javadir%\..") do set "repodir=%%~fI"
set "scratch=%SUCI_BENCH_SCRATCH%"
if "%scratch%"=="" set "scratch=%USERPROFILE%\suci-bench-scratch\s14-bench"
set "out=%scratch%\result"
if not exist "%out%" mkdir "%out%"
if not exist "%scratch%\tmp" mkdir "%scratch%\tmp"
set "models=%SUCI_TEST_MODELS_DIR%"
if "%models%"=="" set "models=%repodir%\models"
set "db=%SUCI_BENCH_DB_URL%"
if "%db%"=="" set "db=jdbc:postgresql://localhost:55432/postgres"
set "dbuser=%SUCI_TEST_DB_USER%"
if "%dbuser%"=="" set "dbuser=postgres"
if "%SUCI_TEST_DB_PASSWORD%"=="" set "SUCI_TEST_DB_PASSWORD=t"
if "%BENCH_HEAP%"=="" set "BENCH_HEAP=2g"
if "%AUDIT_ITEMS%"=="" set "AUDIT_ITEMS=2100"
set "JAVA_TOOL_OPTIONS=-Xmx%BENCH_HEAP% %JAVA_TOOL_OPTIONS%"
set "repo=%MAVEN_REPO%"
if "%repo%"=="" set "repo=%USERPROFILE%\suci-bench-scratch\lake-m2"
set "image=unknown"
for /f "delims=" %%h in ('git -C "%repodir%" rev-parse --short^=12 HEAD 2^>nul') do set "image=%%h"
python -I "%javadir%\suci-eval\tools\generate_librarian_exam.py" --bench %AUDIT_ITEMS% --out "%out%"
if errorlevel 1 (echo s14-bench: the audit items could not be written. 1>&2 & exit /b 2)
cd /d "%javadir%"
call mvnw.cmd -q -o -Dmaven.repo.local="%repo%" -Djava.io.tmpdir="%scratch%\tmp" -pl suci-app -am test -Dtest=LibrarianBenchRun ^
  -Dsurefire.failIfNoSpecifiedTests=false -Dsuci.bench.args="--s14 --out %out% --scratch %scratch% --image %image% --limits %repodir%\docs\LIMITS.md --models-dir %models% --db-url %db% --db-user %dbuser% %*"
if errorlevel 1 (echo s14-bench: the bench failed. 1>&2 & exit /b 1)
if not exist "%out%\s14-bench.json" (echo s14-bench: no figures were written: the run did not start. 1>&2 & exit /b 2)
type "%out%\s14-bench.limits.md"
echo s14-bench: figures in %out%\s14-bench.json
exit /b 0
