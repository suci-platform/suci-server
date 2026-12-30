@echo off
rem Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
rem The Shelves proof on Windows: the same run as s13-proof.sh (read it for what it runs and needs), through mvnw.cmd, without heavy.sh.
rem   suci-eval\bin\s13-proof.cmd [result-folder]
rem Exit status: 0 pass, 1 fail, 2 not run. Figures, recorded only: <result-folder>\s13-proof-figures.txt (default java\suci-shelves\target\s13-proof).
setlocal
cd /d "%~dp0..\.."
set "out=%~1"
if "%out%"=="" set "out=%CD%\suci-shelves\target\s13-proof"
if not exist "%out%" mkdir "%out%"
set "figures=%out%\s13-proof-figures.txt"
del /q "%figures%" 2>nul
set "SUCI_PROOF_FIGURES=%figures%"
if "%SUCI_TEST_DB_URL%"=="" set "SUCI_TEST_DB_URL=jdbc:postgresql://localhost:55432/postgres"
if "%SUCI_TEST_DB_USER%"=="" set "SUCI_TEST_DB_USER=postgres"
if "%SUCI_TEST_DB_PASSWORD%"=="" set "SUCI_TEST_DB_PASSWORD=t"
set "repo=%MAVEN_REPO%"
if "%repo%"=="" set "repo=%USERPROFILE%\suci-bench-scratch\lake-m2"
set "tmp=%CD%\build-tmp-s13-proof"
if not exist "%tmp%" mkdir "%tmp%"
call mvnw.cmd -q -o -Dmaven.repo.local="%repo%" -Djava.io.tmpdir="%tmp%" -pl suci-shelves -am test ^
  -Dtest=ShelfProofTest -Dsurefire.failIfNoSpecifiedTests=false
set "status=%errorlevel%"
rmdir /s /q "%tmp%" 2>nul
set "lines=0"
if exist "%figures%" for /f %%n in ('findstr /b /l /c:"FIGURE shelf." "%figures%" ^| find /c /v ""') do set "lines=%%n"
if %lines% lss 4 (
  if exist "%figures%" type "%figures%"
  if not "%status%"=="0" (echo s13-proof: fail: the Maven run ended with status %status% before every test had run. 1>&2 & exit /b 1)
  echo s13-proof: not run: the tests were skipped; is SUCI_TEST_DB_URL reachable? 1>&2
  exit /b 2
)
type "%figures%"
if not "%status%"=="0" (echo s13-proof: fail: see the surefire reports in %CD%\suci-shelves\target\surefire-reports. 1>&2 & exit /b 1)
echo s13-proof: pass: %figures%
exit /b 0
