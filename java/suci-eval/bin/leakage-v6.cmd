@echo off
rem Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
rem Leakage v6 on Windows: the same run as leakage-v6.sh (read it for what it runs and needs), through mvnw.cmd, without heavy.sh.
rem   suci-eval\bin\leakage-v6.cmd [result-folder]
rem Exit status: 0 pass, 1 fail, 2 not run. The result is <result-folder>\leakage-v6.json (default java\suci-app\target\leakage-v6).
setlocal
cd /d "%~dp0..\.."
set "out=%~1"
if "%out%"=="" set "out=%CD%\suci-app\target\leakage-v6"
if not exist "%out%" mkdir "%out%"
del /q "%out%\part-*.json" "%out%\leakage-v6.json" "%out%\leakage-v6.md" 2>nul
set "SUCI_LEAKAGE_V6_DIR=%out%"
if "%SUCI_TEST_DB_URL%"=="" set "SUCI_TEST_DB_URL=jdbc:postgresql://localhost:55432/postgres"
if "%SUCI_TEST_DB_USER%"=="" set "SUCI_TEST_DB_USER=postgres"
if "%SUCI_TEST_DB_PASSWORD%"=="" set "SUCI_TEST_DB_PASSWORD=t"
if "%SUCI_TEST_RELAY_DB_URL%"=="" set "SUCI_TEST_RELAY_DB_URL=jdbc:postgresql://127.0.0.1:55433/postgres"
set "repo=%MAVEN_REPO%"
if "%repo%"=="" set "repo=%USERPROFILE%\suci-bench-scratch\lake-m2"
set "tmp=%CD%\build-tmp-leakage-v6"
if not exist "%tmp%" mkdir "%tmp%"
call mvnw.cmd -q -o -Dmaven.repo.local="%repo%" -Djava.io.tmpdir="%tmp%" -Dspring.test.context.cache.maxSize=4 -pl suci-app -am test ^
  -Dtest=LeakageV6* -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.test.failure.ignore=true
rmdir /s /q "%tmp%" 2>nul
if not exist "%out%\leakage-v6.json" (echo leakage-v6: no result was written to %out%: the run did not start. 1>&2 & exit /b 2)
type "%out%\leakage-v6.md"
findstr /c:"\"pass\" : true" "%out%\leakage-v6.json" >nul
if errorlevel 1 (echo leakage-v6: fail: %out%\leakage-v6.json 1>&2 & exit /b 1)
echo leakage-v6: pass: %out%\leakage-v6.json
exit /b 0
