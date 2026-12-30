#!/usr/bin/env bash
# Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
# Leakage v10 (S16 contract section 6, "Proof"), in one command:
#
#   suci-eval/bin/leakage-v10.sh [--gate] [result-folder]
#
# --gate is the quiet run, due before the pilot bank (S18): every timing measurement must start and end with the one-minute load at most 3 (it waits for
# that), no probe may end SHARED, and a machine whose load cannot be read is refused; without it, an overloaded machine (load above the physical
# cores, or SUCI_LEAKAGE_V10_MAX_LOAD) makes a timing result SHARED rather than a finding.
#
# Runs the v10 families against throwaway test databases and real servers (diff: a side hidden, withdrawn, shredded, not yet effective or held
# against a missing Volume for a reader, a curator elsewhere and an agent, sides by instants, a Domain KG the reader cannot read, an agent's
# intersection, and the planted viewer that compares a hidden Volume caught; ripple: the publisher's page with 1,000 hidden dependents against none,
# a task and a notice after the read is lost, no old value for an owner who reads only the new Edition, an edge across a boundary, the run door
# without ripple.oversee, an agent, and the boundary rule switched off caught; store: the stored diff, tasks, notices, runs and every audit line
# searched for text, values and labels, a shred of either card on PostgreSQL and in the lake, and a planted audit line caught; timing: t1 and t1v
# on the diff door, t2, t3 and t5 in two copied worlds (10,000 hidden dependents against none) by the order-balanced paired shift of the medians
# within max(0.5 ms, 2%), K-S beside it, t4 recorded only, and the planted shift of twice the gate) and joins their parts into one
# machine-readable result: <result-folder>/leakage-v10.json (default java/suci-app/target/leakage-v10), with leakage-v10.md beside it. Its
# verdict is PASS only when every family ran, there are no findings or errors, every family's control fired and no timing probe was left
# undecided; SHARED when the only thing missing is a timing judgement the loaded machine refused, the planted shift of twice the gate was found,
# and every one-sided SHARED probe has its own LIMITS line (leakage-v10:<key> in docs/LIMITS.md, or SUCI_LEAKAGE_V10_LIMITS); otherwise such a
# run is VOID (S16 ruling 6), not a pass.
# Exit status: 0 pass, 1 fail, 2 not run, 3 shared (repeat on a quieter machine before the pilot bank), 4 void. It is read from
# <result-folder>/leakage-v10.verdict, the one word LeakageV10.join writes (PASS, FAIL, SHARED, VOID or NOTRUN), and from nothing else: the JSON
# holds each timing probe's own probeVerdict, which a text search would take for the run's.
#
# The correctness cases of section 6 are not leakage probes and are not in this verdict, but the script runs them after it and names them
# beside it (review L8): S16CorrectnessServerTest (suci-app) and RippleKillTest (suci-ripple), their outcome written as one word (PASS or FAIL)
# to <result-folder>/correctness.result. A run whose verdict is PASS but whose correctness cases fail exits 1.
#
# Needs the test PostgreSQL (SUCI_TEST_DB_URL, default localhost:55432), Java 25 (JAVA_HOME), and the offline Maven repository (MAVEN_REPO,
# default ~/suci-bench-scratch/lake-m2). Its temporary files go to ~/suci-bench-scratch/tmp/leakage-v10 and are removed after. Uses heavy.sh
# when it is there.
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
JAVA_DIR="$(cd "$HERE/../.." && pwd)"
REPO_DIR="$(cd "$JAVA_DIR/.." && pwd)"
if [ "${1:-}" = "--gate" ]; then
  export SUCI_LEAKAGE_V10_GATE=true
  shift
fi
OUT="${1:-$JAVA_DIR/suci-app/target/leakage-v10}"
mkdir -p "$OUT" && OUT="$(cd "$OUT" && pwd)"
rm -f "$OUT"/part-*.json "$OUT"/leakage-v10.json "$OUT"/leakage-v10.md "$OUT"/leakage-v10.verdict
export SUCI_LEAKAGE_V10_DIR="$OUT"
if [ -z "${SUCI_LEAKAGE_V10_LIMITS:-}" ] && [ -f "$REPO_DIR/docs/LIMITS.md" ]; then
  export SUCI_LEAKAGE_V10_LIMITS="$REPO_DIR/docs/LIMITS.md"
fi
export SUCI_TEST_DB_URL="${SUCI_TEST_DB_URL:-jdbc:postgresql://localhost:55432/postgres}"
export SUCI_TEST_DB_USER="${SUCI_TEST_DB_USER:-postgres}"
export SUCI_TEST_DB_PASSWORD="${SUCI_TEST_DB_PASSWORD:-t}"
REPO="${MAVEN_REPO:-$HOME/suci-bench-scratch/lake-m2}"
TMP="$HOME/suci-bench-scratch/tmp/leakage-v10"
mkdir -p "$TMP"
HEAVY=()
# six timing probes of up to three measurements of 2 x 700 requests each, two pairs of servers and a world of 10,000 documents: past heavy.sh's 30 minutes
export HEAVY_TIMEOUT="${HEAVY_TIMEOUT:-240m}"
[ -x "$HOME/.cache/drishti-lanes/heavy.sh" ] && HEAVY=("$HOME/.cache/drishti-lanes/heavy.sh")
cd "$JAVA_DIR"
TMPDIR="$TMP" "${HEAVY[@]}" ./mvnw -q -o -Dmaven.repo.local="$REPO" -Djava.io.tmpdir="$TMP" -Dspring.test.context.cache.maxSize=4 -pl suci-app -am test \
  -Dtest='LeakageV10*,V10TimingTest' -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.test.failure.ignore=true
# the correctness cases of section 6, beside the verdict (not in it)
rm -f "$OUT/correctness.result"
if TMPDIR="$TMP" "${HEAVY[@]}" ./mvnw -q -o -Dmaven.repo.local="$REPO" -Djava.io.tmpdir="$TMP" -pl suci-app,suci-ripple -am test \
    -Dtest='S16CorrectnessServerTest,RippleKillTest' -Dsurefire.failIfNoSpecifiedTests=false; then
  echo PASS > "$OUT/correctness.result"
else
  echo FAIL > "$OUT/correctness.result"
fi
CORRECT="$(tr -d '[:space:]' < "$OUT/correctness.result")"
echo "leakage-v10: correctness cases (S16CorrectnessServerTest, RippleKillTest): $CORRECT"
rm -rf "$TMP"
if [ ! -f "$OUT/leakage-v10.verdict" ] || [ ! -f "$OUT/leakage-v10.json" ]; then
  echo "leakage-v10: no result was written to $OUT: the run did not start." >&2
  exit 2
fi
cat "$OUT/leakage-v10.md"
VERDICT="$(tr -d '[:space:]' < "$OUT/leakage-v10.verdict")"
case "$VERDICT" in
  PASS)
    if [ "$CORRECT" != "PASS" ]; then
      echo "leakage-v10: the verdict is PASS, but the correctness cases failed: S16CorrectnessServerTest, RippleKillTest ($OUT/correctness.result)." >&2
      exit 1
    fi
    echo "leakage-v10: pass: $OUT/leakage-v10.json"
    exit 0 ;;
  SHARED)
    echo "leakage-v10: the machine was too loaded to judge every timing probe; repeat the run on a quieter machine ($OUT/leakage-v10.json)." >&2
    exit 3 ;;
  VOID)
    echo "leakage-v10: void, not a pass: the planted shift of twice the gate went unseen, or a one-sided SHARED probe has no LIMITS line ($OUT/leakage-v10.json)." >&2
    exit 4 ;;
  NOTRUN)
    echo "leakage-v10: not run: no family wrote a part ($OUT/leakage-v10.json)." >&2
    exit 2 ;;
  FAIL)
    echo "leakage-v10: fail: $OUT/leakage-v10.json" >&2
    exit 1 ;;
  *)
    echo "leakage-v10: fail: the verdict file holds '$VERDICT', which is no verdict ($OUT/leakage-v10.verdict)." >&2
    exit 1 ;;
esac
