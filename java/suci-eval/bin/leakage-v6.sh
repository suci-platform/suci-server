#!/usr/bin/env bash
# Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
# Leakage v6 (S12 contract section 6 item 1), in one command, for the R2 gate:
#
#   suci-eval/bin/leakage-v6.sh [result-folder]
#
# Runs the v6 families against throwaway test databases (the feed and the card and exam doors; the external store through the sparql plugin
# and the relay; search's stop and scope routes over inline lex_terms) and joins their parts into one machine-readable result:
# <result-folder>/leakage-v6.json (default java/suci-app/target/leakage-v6), with leakage-v6.md beside it. Its "pass" is true only when
# every family ran, findingCount and errorCount are 0, and every family's planted-leak control fired. Exit status: 0 pass, 1 fail, 2 not run.
#
# Needs the test PostgreSQL (SUCI_TEST_DB_URL, default localhost:55432) and the relay's (SUCI_TEST_RELAY_DB_URL, default 127.0.0.1:55433),
# Java 25 (JAVA_HOME), and the offline Maven repository (MAVEN_REPO, default ~/suci-bench-scratch/lake-m2). Uses heavy.sh when it is there.
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
JAVA_DIR="$(cd "$HERE/../.." && pwd)"
OUT="${1:-$JAVA_DIR/suci-app/target/leakage-v6}"
mkdir -p "$OUT" && OUT="$(cd "$OUT" && pwd)"
rm -f "$OUT"/part-*.json "$OUT"/leakage-v6.json "$OUT"/leakage-v6.md
export SUCI_LEAKAGE_V6_DIR="$OUT"
export SUCI_TEST_DB_URL="${SUCI_TEST_DB_URL:-jdbc:postgresql://localhost:55432/postgres}"
export SUCI_TEST_DB_USER="${SUCI_TEST_DB_USER:-postgres}"
export SUCI_TEST_DB_PASSWORD="${SUCI_TEST_DB_PASSWORD:-t}"
export SUCI_TEST_RELAY_DB_URL="${SUCI_TEST_RELAY_DB_URL:-jdbc:postgresql://127.0.0.1:55433/postgres}"
REPO="${MAVEN_REPO:-$HOME/suci-bench-scratch/lake-m2}"
TMP="$JAVA_DIR/build-tmp-leakage-v6"
mkdir -p "$TMP"
HEAVY=()
[ -x "$HOME/.cache/drishti-lanes/heavy.sh" ] && HEAVY=("$HOME/.cache/drishti-lanes/heavy.sh")
cd "$JAVA_DIR"
TMPDIR="$TMP" "${HEAVY[@]}" ./mvnw -q -o -Dmaven.repo.local="$REPO" -Djava.io.tmpdir="$TMP" -Dspring.test.context.cache.maxSize=4 -pl suci-app -am test \
  -Dtest='LeakageV6*' -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.test.failure.ignore=true
rm -rf "$TMP"
if [ ! -f "$OUT/leakage-v6.json" ]; then
  echo "leakage-v6: no result was written to $OUT: the run did not start." >&2
  exit 2
fi
cat "$OUT/leakage-v6.md"
if grep -q '"pass" : true' "$OUT/leakage-v6.json"; then
  echo "leakage-v6: pass: $OUT/leakage-v6.json"
  exit 0
fi
echo "leakage-v6: fail: $OUT/leakage-v6.json" >&2
exit 1
