#!/bin/sh
# Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
# The pilot kit (S18): Bank of Example on this machine, with the same class (com.ash.suci.eval.pilot.PilotKit) as the server's jar. On Windows use
# bin\pilot.cmd. Temporary files stay under the home, never in /tmp.
#   bin/pilot.sh install --home ~/suci-pilot [--db-url URL] [--db-user U] [--db-password-file F] [--port N] [--models-dir D]
#   bin/pilot.sh seed --home ~/suci-pilot [--replay]
#   bin/pilot.sh check|start|stop|remove --home ~/suci-pilot
here=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
jar="${SUCI_SERVER_JAR:-$here/../java/suci-app/target/suci-app-0.1.0-SNAPSHOT.jar}"
[ -f "$jar" ] || { echo "pilot: no $jar; build it with: (cd java && ./mvnw -o package -DskipTests -pl suci-app -am)" >&2; exit 2; }
home=""
previous=""
for a in "$@"; do
  [ "$previous" = "--home" ] && home="$a"
  previous="$a"
done
# the kit's own temporary files: under the home once it exists, else beside this checkout, never the system's
tmp="$here/../java/build-tmp"
[ -n "$home" ] && [ -d "$home/tmp" ] && tmp="$home/tmp"
mkdir -p "$tmp" || exit 2
models=""
[ -d "$here/../../suci-models" ] && models="-Dsuci.models.checkout-dir=$(CDPATH= cd -- "$here/../../suci-models" && pwd)"
exec "${JAVA:-java}" -Djava.io.tmpdir="$tmp" ${models:+"$models"} -cp "$jar" -Dloader.main=com.ash.suci.eval.pilot.PilotKit \
  org.springframework.boot.loader.launch.PropertiesLauncher "$@"
