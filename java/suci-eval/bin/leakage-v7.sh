#!/usr/bin/env bash
# Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
# Leakage v7 (S13 contract section 8, gate items 1 and 2), in one command:
#
#   suci-eval/bin/leakage-v7.sh [--gate] [result-folder]
#
# --gate is the quiet run, due before the pilot bank (S18): every timing measurement must start and end with the one-minute load at most 3 (it waits for
# that) and no probe may end SHARED; without it, an overloaded machine (load above the physical cores, or SUCI_LEAKAGE_V7_MAX_LOAD) makes a
# shift SHARED rather than a finding.
#
# Runs the v7 families against throwaway test databases (shelves: per-reader membership, the one 404, no counts, rule text, preview, Study
# Tables, agents, as-of, shreds, rule locality; tierc: a Shelf as the scope of graph, facts and search on PostgreSQL; store: the same through
# the sparql plugin and the relay; language: the bundled model's language hold; timing: the seven timing probes on two copied worlds) and joins
# their parts into one machine-readable result: <result-folder>/leakage-v7.json (default java/suci-app/target/leakage-v7), with leakage-v7.md
# beside it. Its verdict is PASS only when every family ran, there are no findings or errors, every family's planted-leak control fired and no
# timing probe was left undecided; SHARED when the only thing missing is a timing judgement the loaded machine refused.
# A SHARED run counts only if the planted timing shift was detected in it; if not, the run is VOID (not a pass).
# Exit status: 0 pass, 1 fail, 2 not run, 3 shared (repeat on a quieter machine before the pilot bank), 4 void. It is read from
# <result-folder>/leakage-v7.verdict, the one word LeakageV7.join writes (PASS, FAIL, SHARED, VOID or NOTRUN), and from nothing else: the JSON
# holds each timing probe's own probeVerdict, which a text search would take for the run's.
#
# Needs the test PostgreSQL (SUCI_TEST_DB_URL, default localhost:55432) and the relay's (SUCI_TEST_RELAY_DB_URL, default 127.0.0.1:55433),
# Java 25 (JAVA_HOME), and the offline Maven repository (MAVEN_REPO, default ~/suci-bench-scratch/lake-m2). Uses heavy.sh when it is there.
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
JAVA_DIR="$(cd "$HERE/../.." && pwd)"
if [ "${1:-}" = "--gate" ]; then
  export SUCI_LEAKAGE_V7_GATE=true
  shift
fi
OUT="${1:-$JAVA_DIR/suci-app/target/leakage-v7}"
mkdir -p "$OUT" && OUT="$(cd "$OUT" && pwd)"
rm -f "$OUT"/part-*.json "$OUT"/leakage-v7.json "$OUT"/leakage-v7.md "$OUT"/leakage-v7.verdict
export SUCI_LEAKAGE_V7_DIR="$OUT"
export SUCI_TEST_DB_URL="${SUCI_TEST_DB_URL:-jdbc:postgresql://localhost:55432/postgres}"
export SUCI_TEST_DB_USER="${SUCI_TEST_DB_USER:-postgres}"
export SUCI_TEST_DB_PASSWORD="${SUCI_TEST_DB_PASSWORD:-t}"
export SUCI_TEST_RELAY_DB_URL="${SUCI_TEST_RELAY_DB_URL:-jdbc:postgresql://127.0.0.1:55433/postgres}"
REPO="${MAVEN_REPO:-$HOME/suci-bench-scratch/lake-m2}"
TMP="$JAVA_DIR/build-tmp-leakage-v7"
mkdir -p "$TMP"
HEAVY=()
# the timing family alone takes about 15 minutes on a loaded machine, and --gate may wait up to an hour for a quiet one: past heavy.sh's 30
export HEAVY_TIMEOUT="${HEAVY_TIMEOUT:-180m}"
[ -x "$HOME/.cache/drishti-lanes/heavy.sh" ] && HEAVY=("$HOME/.cache/drishti-lanes/heavy.sh")
cd "$JAVA_DIR"
TMPDIR="$TMP" "${HEAVY[@]}" ./mvnw -q -o -Dmaven.repo.local="$REPO" -Djava.io.tmpdir="$TMP" -Dspring.test.context.cache.maxSize=4 -pl suci-app -am test \
  -Dtest='LeakageV7*' -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.test.failure.ignore=true
rm -rf "$TMP"
if [ ! -f "$OUT/leakage-v7.verdict" ] || [ ! -f "$OUT/leakage-v7.json" ]; then
  echo "leakage-v7: no result was written to $OUT: the run did not start." >&2
  exit 2
fi
cat "$OUT/leakage-v7.md"
VERDICT="$(tr -d '[:space:]' < "$OUT/leakage-v7.verdict")"
case "$VERDICT" in
  PASS)
    echo "leakage-v7: pass: $OUT/leakage-v7.json"
    exit 0 ;;
  SHARED)
    echo "leakage-v7: the machine was too loaded to judge every timing probe; repeat the run on a quieter machine ($OUT/leakage-v7.json)." >&2
    exit 3 ;;
  VOID)
    echo "leakage-v7: void, not a pass: the machine was too loaded to detect even the planted timing shift ($OUT/leakage-v7.json)." >&2
    exit 4 ;;
  NOTRUN)
    echo "leakage-v7: not run: no family wrote a part ($OUT/leakage-v7.json)." >&2
    exit 2 ;;
  FAIL)
    echo "leakage-v7: fail: $OUT/leakage-v7.json" >&2
    exit 1 ;;
  *)
    echo "leakage-v7: fail: the verdict file holds '$VERDICT', which is no verdict ($OUT/leakage-v7.verdict)." >&2
    exit 1 ;;
esac
