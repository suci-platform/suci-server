#!/usr/bin/env bash
# Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
# Leakage v7 (S13 contract section 8, gate items 1 and 2), in one command:
#
#   suci-eval/bin/leakage-v7.sh [result-folder]
#
# Runs the v7 families against throwaway test databases (shelves: per-reader membership, the one 404, no counts, rule text, preview, Study
# Tables, agents, as-of, shreds, rule locality; tierc: a Shelf as the scope of graph, facts and search on PostgreSQL; store: the same through
# the sparql plugin and the relay; language: the bundled model's language hold; timing: the seven timing probes on two copied worlds) and joins
# their parts into one machine-readable result: <result-folder>/leakage-v7.json (default java/suci-app/target/leakage-v7), with leakage-v7.md
# beside it. Its verdict is PASS only when every family ran, there are no findings or errors, every family's planted-leak control fired and no
# timing probe was left undecided; SHARED when the only thing missing is a timing judgement the loaded machine refused.
# Exit status: 0 pass, 1 fail, 2 not run, 3 shared (repeat on a quieter machine).
#
# Needs the test PostgreSQL (SUCI_TEST_DB_URL, default localhost:55432) and the relay's (SUCI_TEST_RELAY_DB_URL, default 127.0.0.1:55433),
# Java 25 (JAVA_HOME), and the offline Maven repository (MAVEN_REPO, default ~/suci-bench-scratch/lake-m2). Uses heavy.sh when it is there.
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
JAVA_DIR="$(cd "$HERE/../.." && pwd)"
OUT="${1:-$JAVA_DIR/suci-app/target/leakage-v7}"
mkdir -p "$OUT" && OUT="$(cd "$OUT" && pwd)"
rm -f "$OUT"/part-*.json "$OUT"/leakage-v7.json "$OUT"/leakage-v7.md
export SUCI_LEAKAGE_V7_DIR="$OUT"
export SUCI_TEST_DB_URL="${SUCI_TEST_DB_URL:-jdbc:postgresql://localhost:55432/postgres}"
export SUCI_TEST_DB_USER="${SUCI_TEST_DB_USER:-postgres}"
export SUCI_TEST_DB_PASSWORD="${SUCI_TEST_DB_PASSWORD:-t}"
export SUCI_TEST_RELAY_DB_URL="${SUCI_TEST_RELAY_DB_URL:-jdbc:postgresql://127.0.0.1:55433/postgres}"
REPO="${MAVEN_REPO:-$HOME/suci-bench-scratch/lake-m2}"
TMP="$JAVA_DIR/build-tmp-leakage-v7"
mkdir -p "$TMP"
HEAVY=()
[ -x "$HOME/.cache/drishti-lanes/heavy.sh" ] && HEAVY=("$HOME/.cache/drishti-lanes/heavy.sh")
cd "$JAVA_DIR"
TMPDIR="$TMP" "${HEAVY[@]}" ./mvnw -q -o -Dmaven.repo.local="$REPO" -Djava.io.tmpdir="$TMP" -Dspring.test.context.cache.maxSize=4 -pl suci-app -am test \
  -Dtest='LeakageV7*' -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.test.failure.ignore=true
rm -rf "$TMP"
if [ ! -f "$OUT/leakage-v7.json" ]; then
  echo "leakage-v7: no result was written to $OUT: the run did not start." >&2
  exit 2
fi
cat "$OUT/leakage-v7.md"
if grep -q '"verdict" : "PASS"' "$OUT/leakage-v7.json"; then
  echo "leakage-v7: pass: $OUT/leakage-v7.json"
  exit 0
fi
if grep -q '"verdict" : "SHARED"' "$OUT/leakage-v7.json"; then
  echo "leakage-v7: the machine was too loaded to judge every timing probe; repeat the run on a quieter machine ($OUT/leakage-v7.json)." >&2
  exit 3
fi
echo "leakage-v7: fail: $OUT/leakage-v7.json" >&2
exit 1
