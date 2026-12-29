@echo off
rem Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
rem suci-eval on Windows: the same Java entry point as bin/suci-eval (com.ash.suci.eval.exam.ExamCli, in the server jar).
rem   bin\suci-eval.cmd exam list
rem   bin\suci-eval.cmd exam run --server https://suci.example --token-file %USERPROFILE%\.suci\token --exam t1-rules --card <uuid>
rem   bin\suci-eval.cmd exam verify --report exam-t1\report.json --signature exam-t1\report.sig.json
setlocal
set "jar=%SUCI_SERVER_JAR%"
if "%jar%"=="" set "jar=%~dp0..\java\suci-app\target\suci-app-0.1.0-SNAPSHOT.jar"
if not exist "%jar%" (echo suci-eval: no %jar%; build it with: cd java ^&^& mvnw -o package -DskipTests -pl suci-app -am 1>&2 & exit /b 2)
java -cp "%jar%" -Dloader.main=com.ash.suci.eval.exam.ExamCli org.springframework.boot.loader.launch.PropertiesLauncher %*
exit /b %ERRORLEVEL%
