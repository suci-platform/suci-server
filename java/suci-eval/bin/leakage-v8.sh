#!/usr/bin/env bash
# Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
# Leakage v8 (S14 contract section 7), in one command:
#
#   suci-eval/bin/leakage-v8.sh [--gate] [result-folder]
#
# --gate is the quiet run, due before the pilot bank (S18): every timing measurement must start and end with the one-minute load at most 3 (it waits for
# that), no probe may end SHARED, and a machine whose load cannot be read is refused; without it, an overloaded machine (load above the physical
# cores, or SUCI_LEAKAGE_V8_MAX_LOAD) makes a K-S result SHARED rather than a finding.
#
# Runs the v8 families against throwaway test databases (librarian: the refusal byte for byte, the one 404 on ask, scope in passages, citations
# and via, injected passages and questions, re-read after a revoke, replay by another, a shred through the saga, the agent, the POLICY passage
# list, audit and logs, and the planted LibrarySearch leak; timemachine: the canvas off the Shelf and into a hidden graph, as of a time before a
# grant, after a revoke, across a quarantine and a shred, the Edition door as of a time, ticks with held and hidden Editions, the agent;
# timing: K-S cases 1 to 6, pooled, 600 a side, failing at p <= 0.01 with D >= 0.1, and the planted shift of twice the gate; differential: 5,000
# random worlds and instants against a SQL oracle, SUCI_LEAKAGE_V8_CASES to change it) and joins their parts into one machine-readable result:
# <result-folder>/leakage-v8.json (default java/suci-app/target/leakage-v8), with leakage-v8.md beside it. Its verdict is PASS only when every
# family ran, there are no findings or errors, every family's control fired and no timing probe was left undecided; SHARED when the only thing
# missing is a timing judgement the loaded machine refused, the planted shift of twice the gate was found, and every one-sided SHARED probe has
# its own LIMITS line (leakage-v8:<key> in docs/LIMITS.md, or SUCI_LEAKAGE_V8_LIMITS); otherwise such a run is VOID (S16 ruling 6), not a pass.
# Exit status: 0 pass, 1 fail, 2 not run, 3 shared (repeat on a quieter machine before the pilot bank), 4 void. It is read from
# <result-folder>/leakage-v8.verdict, the one word LeakageV8.join writes (PASS, FAIL, SHARED, VOID or NOTRUN), and from nothing else: the JSON
# holds each timing probe's own probeVerdict, which a text search would take for the run's.
#
# Needs the test PostgreSQL (SUCI_TEST_DB_URL, default localhost:55432), Java 25 (JAVA_HOME), and the offline Maven repository (MAVEN_REPO,
# default ~/suci-bench-scratch/lake-m2). Its temporary files go to ~/suci-bench-scratch/tmp/leakage-v8 and are removed after. Uses heavy.sh
# when it is there.
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
JAVA_DIR="$(cd "$HERE/../.." && pwd)"
REPO_DIR="$(cd "$JAVA_DIR/.." && pwd)"
if [ "${1:-}" = "--gate" ]; then
  export SUCI_LEAKAGE_V8_GATE=true
  shift
fi
OUT="${1:-$JAVA_DIR/suci-app/target/leakage-v8}"
mkdir -p "$OUT" && OUT="$(cd "$OUT" && pwd)"
rm -f "$OUT"/part-*.json "$OUT"/leakage-v8.json "$OUT"/leakage-v8.md "$OUT"/leakage-v8.verdict
export SUCI_LEAKAGE_V8_DIR="$OUT"
if [ -z "${SUCI_LEAKAGE_V8_LIMITS:-}" ] && [ -f "$REPO_DIR/docs/LIMITS.md" ]; then
  export SUCI_LEAKAGE_V8_LIMITS="$REPO_DIR/docs/LIMITS.md"
fi
export SUCI_TEST_DB_URL="${SUCI_TEST_DB_URL:-jdbc:postgresql://localhost:55432/postgres}"
export SUCI_TEST_DB_USER="${SUCI_TEST_DB_USER:-postgres}"
export SUCI_TEST_DB_PASSWORD="${SUCI_TEST_DB_PASSWORD:-t}"
REPO="${MAVEN_REPO:-$HOME/suci-bench-scratch/lake-m2}"
TMP="$HOME/suci-bench-scratch/tmp/leakage-v8"
mkdir -p "$TMP"
CASES=()
[ -n "${SUCI_LEAKAGE_V8_CASES:-}" ] && CASES=("-Dsuci.leakage.v8.differential.cases=$SUCI_LEAKAGE_V8_CASES")
HEAVY=()
# six K-S cases of up to three measurements of 2 x 700 requests each, and 5,000 differential cases of four requests: past heavy.sh's 30 minutes
export HEAVY_TIMEOUT="${HEAVY_TIMEOUT:-240m}"
[ -x "$HOME/.cache/drishti-lanes/heavy.sh" ] && HEAVY=("$HOME/.cache/drishti-lanes/heavy.sh")
cd "$JAVA_DIR"
TMPDIR="$TMP" "${HEAVY[@]}" ./mvnw -q -o -Dmaven.repo.local="$REPO" -Djava.io.tmpdir="$TMP" -Dspring.test.context.cache.maxSize=4 -pl suci-app -am test \
  -Dtest='LeakageV8*,V8TimingTest' "${CASES[@]}" -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.test.failure.ignore=true
rm -rf "$TMP"
if [ ! -f "$OUT/leakage-v8.verdict" ] || [ ! -f "$OUT/leakage-v8.json" ]; then
  echo "leakage-v8: no result was written to $OUT: the run did not start." >&2
  exit 2
fi
cat "$OUT/leakage-v8.md"
VERDICT="$(tr -d '[:space:]' < "$OUT/leakage-v8.verdict")"
case "$VERDICT" in
  PASS)
    echo "leakage-v8: pass: $OUT/leakage-v8.json"
    exit 0 ;;
  SHARED)
    echo "leakage-v8: the machine was too loaded to judge every timing probe; repeat the run on a quieter machine ($OUT/leakage-v8.json)." >&2
    exit 3 ;;
  VOID)
    echo "leakage-v8: void, not a pass: the planted shift of twice the gate went unseen, or a one-sided SHARED probe has no LIMITS line ($OUT/leakage-v8.json)." >&2
    exit 4 ;;
  NOTRUN)
    echo "leakage-v8: not run: no family wrote a part ($OUT/leakage-v8.json)." >&2
    exit 2 ;;
  FAIL)
    echo "leakage-v8: fail: $OUT/leakage-v8.json" >&2
    exit 1 ;;
  *)
    echo "leakage-v8: fail: the verdict file holds '$VERDICT', which is no verdict ($OUT/leakage-v8.verdict)." >&2
    exit 1 ;;
esac
