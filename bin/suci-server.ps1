# Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Suci Server. Proprietary: see LICENSE.
# suci-server on Windows (PowerShell): the same start as bin/suci-server and bin\suci-server.cmd (see docs\WINDOWS.md; not yet tested on
# Windows by us). Its temporary files stay in its own folder, never in $env:TEMP:
#   SUCI_TEMP_DIR if set (kept as it is: it may be shared), else <SUCI_HOME>\tmp (emptied first: what a killed run left).
# The JVM reads java.io.tmpdir once, at start, so it must be given here; setting it later does not reach Tomcat or the lake.
#   $env:SUCI_HOME = 'C:\ProgramData\Suci'
#   .\bin\suci-server.ps1 '-Dsuci.settings.file=C:\ProgramData\Suci\base.ini,C:\ProgramData\Suci\secrets.ini'
# From a checkout the embedding model is the checked-in models\ folder, unless suci.search.embed.models-dir is given.
# Java is $env:JAVA_HOME\bin\java.exe when JAVA_HOME is set, else java on the PATH. Quote -D options: PowerShell splits them at the dot.
$ErrorActionPreference = 'Stop'
$here = $PSScriptRoot
$jar = if ($env:SUCI_SERVER_JAR) { $env:SUCI_SERVER_JAR } else { Join-Path $here '..\java\suci-app\target\suci-app-0.1.0-SNAPSHOT.jar' }
if (-not (Test-Path -LiteralPath $jar -PathType Leaf)) {
    [Console]::Error.WriteLine("suci-server: no $jar; build it with: cd java; .\mvnw.cmd install")
    exit 2
}
$home_ = if ($env:SUCI_HOME) { $env:SUCI_HOME } else { '.' }
if ($env:SUCI_TEMP_DIR) {
    $tmp = $env:SUCI_TEMP_DIR
} else {
    $tmp = Join-Path $home_ 'tmp'
    if (Test-Path -LiteralPath $tmp) { Remove-Item -LiteralPath $tmp -Recurse -Force }
}
New-Item -ItemType Directory -Force -Path $tmp | Out-Null
$tmp = (Resolve-Path -LiteralPath $tmp).ProviderPath
$java = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin\java.exe' } else { 'java' }
$opts = @()
if ($env:JAVA_OPTS) { $opts = $env:JAVA_OPTS -split '\s+' | Where-Object { $_ } }
$javaArgs = @('--enable-native-access=ALL-UNNAMED') + $opts + @("-Djava.io.tmpdir=$tmp")
$models = Join-Path $here '..\models'
if ((" $env:JAVA_OPTS $args " -notmatch 'suci\.search\.embed\.models-dir') -and -not $env:SUCI_SERVER_JAR -and (Test-Path -LiteralPath $models -PathType Container)) {
    $javaArgs += "-Dsuci.search.embed.models-dir=$((Resolve-Path -LiteralPath $models).ProviderPath)"
}
$javaArgs += $args
$javaArgs += @('-jar', $jar)
& $java @javaArgs
exit $LASTEXITCODE
