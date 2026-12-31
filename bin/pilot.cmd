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
set "tmpdir=%~dp0..\java\build-tmp"
if not exist "%tmpdir%" mkdir "%tmpdir%"
set "models="
if exist "%~dp0..\..\suci-models\" set models="-Dsuci.models.checkout-dir=%~dp0..\..\suci-models"
java "-Djava.io.tmpdir=%tmpdir%" %models% -cp "%jar%" -Dloader.main=com.ash.suci.eval.pilot.PilotKit org.springframework.boot.loader.launch.PropertiesLauncher %*
exit /b %ERRORLEVEL%
