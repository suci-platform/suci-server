@echo off
rem Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
rem The R2 gate on Windows: the same steps and options as r2-gate.sh (read it for what each step runs and needs), through mvnw.cmd,
rem without heavy.sh. Docker volumes are listed when docker is on the PATH.
rem Items 3 and 6 (step fresh): every model in models.lock has a matching shipped card, approved with its signed exam report from
rem --exam-evidence; any other folder under models\ is held; a swap without a card is refused.
rem   suci-eval\bin\r2-gate.cmd --exam-evidence DIR [--out DIR] [--steps leakage,fresh,feed,conformance,search,tests,report] ...
rem Exit status: 0 every item passed, 1 an item failed or did not run, 2 the gate could not run.
setlocal EnableDelayedExpansion
cd /d "%~dp0..\.."
set "JAVA_DIR=%CD%"
for %%I in ("%JAVA_DIR%\..") do set "REPO=%%~fI"
set "PLATFORM=%SUCI_PLATFORM_DIR%"
if "%PLATFORM%"=="" if exist "%REPO%\..\suci-ml" for %%I in ("%REPO%\..") do set "PLATFORM=%%~fI"
set "OUT=%JAVA_DIR%\suci-eval\target\r2-gate"
set "LEAKAGE_DIR=" & set "FEED_POSITIONS=1000000" & set "FEED_HOLD_MS=10000" & set "MIN_FEED=1000000"
set "TIER2=" & set "TIER2_LABELS=person,organisation" & set "TIER2_SHA=" & set "EVIDENCE=" & set "MODELS_LOCK=" & set "KEY_FILE="
set "RUN_TESTS=0" & set "STEPS=leakage,fresh,feed,conformance,search,tests,report"
set "B_maven-verify=" & set "B_console-pytest=" & set "B_ml-pytest=" & set "B_testdata-pytest="
if not "%PLATFORM%"=="" if exist "%PLATFORM%\suci-ml\models\models.lock" set "MODELS_LOCK=%PLATFORM%\suci-ml\models\models.lock"

:args
if "%~1"=="" goto parsed
if "%~1"=="--run-tests" (set "RUN_TESTS=1" & shift & goto args)
if "%~2"=="" (echo r2-gate: the option %~1 needs a value. 1>&2 & exit /b 2)
set "known=0"
for %%O in (out:OUT leakage-dir:LEAKAGE_DIR feed-positions:FEED_POSITIONS feed-hold-ms:FEED_HOLD_MS min-feed-positions:MIN_FEED
  tier2-endpoint:TIER2 tier2-labels:TIER2_LABELS tier2-model-sha256:TIER2_SHA exam-evidence:EVIDENCE models-lock:MODELS_LOCK key-file:KEY_FILE
  steps:STEPS maven-verify:B_maven-verify console-pytest:B_console-pytest ml-pytest:B_ml-pytest testdata-pytest:B_testdata-pytest) do (
  for /f "tokens=1,2 delims=:" %%a in ("%%O") do if "%~1"=="--%%a" (set "%%b=%~2" & set "known=1")
)
if "%known%"=="0" (echo r2-gate: there is no option %~1. 1>&2 & exit /b 2)
shift & shift
goto args
:parsed

if not exist "%OUT%" mkdir "%OUT%"
for %%I in ("%OUT%") do set "OUT=%%~fI"
if not exist "%OUT%\parts" mkdir "%OUT%\parts"
if not exist "%OUT%\builds" mkdir "%OUT%\builds"
if not exist "%OUT%\cleanup" mkdir "%OUT%\cleanup"
if "%SUCI_TEST_DB_URL%"=="" set "SUCI_TEST_DB_URL=jdbc:postgresql://localhost:55432/postgres"
if "%SUCI_TEST_DB_USER%"=="" set "SUCI_TEST_DB_USER=postgres"
if "%SUCI_TEST_DB_PASSWORD%"=="" set "SUCI_TEST_DB_PASSWORD=t"
if "%SUCI_TEST_RELAY_DB_URL%"=="" set "SUCI_TEST_RELAY_DB_URL=jdbc:postgresql://127.0.0.1:55433/postgres"
if not "%SUCI_JAVA_HOME%"=="" set "JAVA_HOME=%SUCI_JAVA_HOME%"
set "M2=%MAVEN_REPO%"
if "%M2%"=="" set "M2=%USERPROFILE%\suci-bench-scratch\lake-m2"
set "TMPD=%JAVA_DIR%\build-tmp-r2-gate"
set "LEAK=%LEAKAGE_DIR%"
if "%LEAK%"=="" set "LEAK=%OUT%\leakage"

call :has leakage && if "%LEAKAGE_DIR%"=="" (
  echo r2-gate: item 1: leakage v6
  call "%~dp0leakage-v6.cmd" "%OUT%\leakage"
)
call :has fresh && (
  echo r2-gate: items 3 and 6: determinism and model cards
  del /q "%OUT%\parts\determinism.json" "%OUT%\parts\models.json" 2>nul
  set "SUCI_R2_GATE_DIR=%OUT%\parts" & set "SUCI_R2_TIER2_ENDPOINT=%TIER2%" & set "SUCI_R2_TIER2_LABELS=%TIER2_LABELS%"
  set "SUCI_R2_TIER2_MODEL_SHA256=%TIER2_SHA%" & set "SUCI_R2_EXAM_EVIDENCE=%EVIDENCE%" & set "SUCI_R2_MODELS_LOCK=%MODELS_LOCK%"
  call :mvn "suci-app" "R2GateDeterminismTest,R2GateModelsServerTest"
)
call :has feed && (
  echo r2-gate: item 4: the feed over %FEED_POSITIONS% positions
  del /q "%OUT%\parts\feed.json" 2>nul
  set "SUCI_R2_GATE_DIR=%OUT%\parts" & set "SUCI_R2_FEED_POSITIONS=%FEED_POSITIONS%" & set "SUCI_R2_FEED_HOLD_MS=%FEED_HOLD_MS%"
  call :mvn "suci-app" "R2GateFeedServerTest"
)
call :has conformance && (
  echo r2-gate: item 5: conformance kits and leakage on PostgreSQL and the external store
  for %%M in (suci-graph-kit suci-graph-pg suci-graph-sparql suci-app) do rmdir /s /q "%JAVA_DIR%\%%M\target\surefire-reports" 2>nul
  call :mvn "suci-graph-kit,suci-graph-pg,suci-graph-sparql,suci-app" "*ConformanceTest,SparqlLeakageTest,FusekiLeakageTest,GraphLeakageServerTest"
  rmdir /s /q "%OUT%\conformance" 2>nul
  mkdir "%OUT%\conformance"
  for %%M in (suci-graph-kit suci-graph-pg suci-graph-sparql suci-app) do copy /y "%JAVA_DIR%\%%M\target\surefire-reports\TEST-*.xml" "%OUT%\conformance\" >nul 2>nul
)
call :has search && (
  echo r2-gate: item 2: search by test
  for %%M in (suci-persistence suci-app) do rmdir /s /q "%JAVA_DIR%\%%M\target\surefire-reports" 2>nul
  setlocal
  set "SUCI_TEST_EMBED_MODEL=1"
  call :mvn "suci-persistence,suci-app" "SearchGateServerTest,SearchRoutesLeakageTest,LeakageV6SearchTest,SearchLimitsTest,AsOfReplayTest"
  endlocal
  rmdir /s /q "%OUT%\search" 2>nul
  mkdir "%OUT%\search"
  for %%M in (suci-persistence suci-app) do copy /y "%JAVA_DIR%\%%M\target\surefire-reports\TEST-*.xml" "%OUT%\search\" >nul 2>nul
)
if "%RUN_TESTS%"=="1" call :has tests && (
  echo r2-gate: item 7: full Maven verify and the three pytest suites
  if not exist "%TMPD%" mkdir "%TMPD%"
  call mvnw.cmd -q -o -Dmaven.repo.local="%M2%" -Djava.io.tmpdir="%TMPD%" verify
  echo !ERRORLEVEL!> "%OUT%\builds\maven-verify.exit"
  rmdir /s /q "%TMPD%" 2>nul
  set "B_maven-verify=%OUT%\builds\maven-verify.exit"
  for %%P in (console-pytest:suci-ui ml-pytest:suci-ml testdata-pytest:suci-testdata) do for /f "tokens=1,2 delims=:" %%a in ("%%P") do (
    set "PY=python"
    if exist "%PLATFORM%\%%b" (
      pushd "%PLATFORM%\%%b"
      !PY! -m pytest -q --junitxml "%OUT%\builds\%%a.xml"
      echo !ERRORLEVEL!> "%OUT%\builds\%%a.exit"
      popd
    ) else (echo 2> "%OUT%\builds\%%a.exit")
    set "B_%%a=%OUT%\builds\%%a.exit"
  )
)
call :has report || exit /b 0
echo r2-gate: the report
del /q "%OUT%\cleanup\volumes.txt" 2>nul
where docker >nul 2>nul && docker volume ls -q > "%OUT%\cleanup\volumes.txt" 2>nul
set "ARGS=%OUT%\r2-gate.args"
set "COMMIT=unknown"
for /f %%C in ('git -C "%REPO%" rev-parse HEAD 2^>nul') do set "COMMIT=%%C"
(
  echo --out& echo %OUT%& echo --repo& echo %REPO%& echo --leakage-dir& echo %LEAK%& echo --parts& echo %OUT%\parts
  echo --conformance& echo %OUT%\conformance& echo --min-feed-positions& echo %MIN_FEED%& echo --commit& echo %COMMIT%
  echo --search-tests& echo %OUT%\search
  if not "%EVIDENCE%"=="" (echo --exam-evidence& echo %EVIDENCE%)
  if not "%KEY_FILE%"=="" (echo --key-file& echo %KEY_FILE%)
  for %%K in (maven-verify console-pytest ml-pytest testdata-pytest) do if not "!B_%%K!"=="" (echo --%%K& echo !B_%%K!)
  echo --db-urls& echo %SUCI_TEST_DB_URL%,%SUCI_TEST_RELAY_DB_URL%& echo --db-user& echo %SUCI_TEST_DB_USER%& echo --db-password& echo %SUCI_TEST_DB_PASSWORD%
  if not "%SUCI_TEST_S3_ENDPOINT%"=="" (echo --s3-endpoint& echo %SUCI_TEST_S3_ENDPOINT%& echo --s3-key& echo %SUCI_TEST_S3_ACCESS_KEY%& echo --s3-secret& echo %SUCI_TEST_S3_SECRET_KEY%)
  if exist "%OUT%\cleanup\volumes.txt" (echo --volumes& echo %OUT%\cleanup\volumes.txt)
) > "%ARGS%"
del /q "%ARGS%.exit" 2>nul
call :mvn "suci-eval" "R2GateRun" "-Dsuci.r2.gate.args-file=%ARGS%"
del /q "%ARGS%" 2>nul
if exist "%OUT%\report.md" type "%OUT%\report.md"
set "CODE=2"
if exist "%ARGS%.exit" set /p CODE=<"%ARGS%.exit"
del /q "%ARGS%.exit" 2>nul
if "%CODE%"=="0" (echo r2-gate: PASSED: %OUT%\report.md & exit /b 0)
if "%CODE%"=="1" (echo r2-gate: FAILED: %OUT%\report.md 1>&2 & exit /b 1)
echo r2-gate: the report could not be written (see the test output in java\suci-eval\target\surefire-reports). 1>&2
exit /b 2

:has
echo ,%STEPS%, | findstr /c:",%~1," >nul
exit /b %ERRORLEVEL%

:mvn
if not exist "%TMPD%" mkdir "%TMPD%"
set "EXTRA="
if not "%~3"=="" set EXTRA="%~3"
call mvnw.cmd -q -o -Dmaven.repo.local="%M2%" -Djava.io.tmpdir="%TMPD%" -Dspring.test.context.cache.maxSize=4 -pl "%~1" -am test ^
  "-Dtest=%~2" -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.test.failure.ignore=true %EXTRA%
rmdir /s /q "%TMPD%" 2>nul
exit /b 0
