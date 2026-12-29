@echo off
rem Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Suci Server. Proprietary: see LICENSE.
rem suci-server on Windows: the same start as bin/suci-server (see docs\WINDOWS.md; not yet tested on Windows by us).
rem Its temporary files stay in its own folder, never in %TEMP%:
rem   SUCI_TEMP_DIR if set (kept as it is: it may be shared), else <SUCI_HOME>\tmp (emptied first: what a killed run left).
rem The JVM reads java.io.tmpdir once, at start, so it must be given here; setting it later does not reach Tomcat or the lake.
rem   set SUCI_HOME=C:\ProgramData\Suci
rem   bin\suci-server.cmd -Dsuci.settings.file=C:\ProgramData\Suci\base.ini,C:\ProgramData\Suci\secrets.ini
rem From a checkout the embedding model is the checked-in models\ folder, unless suci.search.embed.models-dir is given.
rem Java is %JAVA_HOME%\bin\java.exe when JAVA_HOME is set, else java on the PATH.
setlocal
set "here=%~dp0"
set "jar=%SUCI_SERVER_JAR%"
if "%jar%"=="" set "jar=%here%..\java\suci-app\target\suci-app-0.1.0-SNAPSHOT.jar"
if not exist "%jar%" (echo suci-server: no %jar%; build it with: cd java ^&^& mvnw install 1>&2 & exit /b 2)
set "home=%SUCI_HOME%"
if "%home%"=="" set "home=."
if not "%SUCI_TEMP_DIR%"=="" (
  set "tmp=%SUCI_TEMP_DIR%"
) else (
  set "tmp=%home%\tmp"
  if exist "%home%\tmp" rmdir /s /q "%home%\tmp"
)
if not exist "%tmp%" mkdir "%tmp%" || exit /b 2
for %%I in ("%tmp%") do set "tmp=%%~fI"
set "java=java"
if not "%JAVA_HOME%"=="" set "java=%JAVA_HOME%\bin\java.exe"
set "models="
set "given= %JAVA_OPTS% %* "
set "given=%given:"=%"
if "%given:suci.search.embed.models-dir=%"=="%given%" if "%SUCI_SERVER_JAR%"=="" if exist "%here%..\models\" (
  for %%I in ("%here%..\models") do set models="-Dsuci.search.embed.models-dir=%%~fI"
)
rem models holds its own quotes, so that when empty it adds no argument; the java line is outside any ( ) block, so ) in an option is safe
"%java%" --enable-native-access=ALL-UNNAMED %JAVA_OPTS% "-Djava.io.tmpdir=%tmp%" %models% %* -jar "%jar%"
exit /b %ERRORLEVEL%
