@echo off
rem Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Suci Server. Proprietary: see LICENSE.
rem suci-admin on Windows: the same as bin/suci-admin (see docs\WINDOWS.md; not yet tested on Windows by us).
rem Build once: cd java && mvnw -pl suci-admin package
rem Its temporary files go to Suci's own folder, never %TEMP%: SUCI_TEMP_DIR if set, else <SUCI_HOME>\tmp (not emptied: a server may use it).
setlocal
set "jar=%SUCI_ADMIN_JAR%"
if "%jar%"=="" set "jar=%~dp0..\java\suci-admin\target\suci-admin.jar"
if not exist "%jar%" (echo suci-admin: no %jar%; build it with: cd java ^&^& mvnw -pl suci-admin package 1>&2 & exit /b 2)
set "home=%SUCI_HOME%"
if "%home%"=="" set "home=."
set "tmp=%SUCI_TEMP_DIR%"
if "%tmp%"=="" set "tmp=%home%\tmp"
if not exist "%tmp%" mkdir "%tmp%" || exit /b 2
for %%I in ("%tmp%") do set "tmp=%%~fI"
set "java=java"
if not "%JAVA_HOME%"=="" set "java=%JAVA_HOME%\bin\java.exe"
"%java%" "-Djava.io.tmpdir=%tmp%" -jar "%jar%" %*
exit /b %ERRORLEVEL%
