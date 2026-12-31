@echo off
rem Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Suci Server. Proprietary: see LICENSE.
rem pilot on Windows: the same Java entry point as bin/pilot.sh (com.ash.suci.eval.pilot.PilotKit, in the server jar).
rem   bin\pilot.cmd install --home %USERPROFILE%\suci-pilot [--db-url URL] [--db-user U] [--db-password-file F] [--port N] [--models-dir D]
rem   bin\pilot.cmd seed --home %USERPROFILE%\suci-pilot [--replay]
rem   bin\pilot.cmd check^|start^|stop^|remove --home %USERPROFILE%\suci-pilot
setlocal
set "jar=%SUCI_SERVER_JAR%"
if "%jar%"=="" set "jar=%~dp0..\java\suci-app\target\suci-app-0.1.0-SNAPSHOT.jar"
if not exist "%jar%" (echo pilot: no %jar%; build it with: cd java ^&^& mvnw -o package -DskipTests -pl suci-app -am 1>&2 & exit /b 2)
rem the kit's own temporary files: under the home once it exists (its tmp folder), else beside this checkout, never the system's
set "home="
set "previous="
for %%a in (%*) do call :arg "%%~a"
set "tmpdir=%~dp0..\java\build-tmp"
if not "%home%"=="" if exist "%home%\tmp\" set "tmpdir=%home%\tmp"
if not exist "%tmpdir%" mkdir "%tmpdir%"
set "java=%JAVA%"
if "%java%"=="" set "java=java"
set "models="
if exist "%~dp0..\..\suci-models\" set models="-Dsuci.models.checkout-dir=%~dp0..\..\suci-models"
"%java%" "-Djava.io.tmpdir=%tmpdir%" %models% -cp "%jar%" -Dloader.main=com.ash.suci.eval.pilot.PilotKit org.springframework.boot.loader.launch.PropertiesLauncher %*
exit /b %ERRORLEVEL%

:arg
if "%previous%"=="--home" set "home=%~1"
set "previous=%~1"
goto :eof
