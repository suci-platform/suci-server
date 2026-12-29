@echo off
rem Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
rem suci-model-cut on Windows: the same Java entry point as bin/suci-model-cut (com.ash.suci.embed.ModelPieces, in the server jar).
rem   bin\suci-model-cut.cmd <folder with the whole files> ..\suci-models\multilingual-e5-small --sha256 <hex>
rem   bin\suci-model-cut.cmd --verify ..\suci-models\multilingual-e5-small
setlocal
set "jar=%SUCI_SERVER_JAR%"
if "%jar%"=="" set "jar=%~dp0..\java\suci-app\target\suci-app-0.1.0-SNAPSHOT.jar"
if not exist "%jar%" (echo suci-model-cut: no %jar%; build it with: cd java ^&^& mvnw install 1>&2 & exit /b 2)
java -cp "%jar%" -Dloader.main=com.ash.suci.embed.ModelPieces org.springframework.boot.loader.launch.PropertiesLauncher %*
exit /b %ERRORLEVEL%
