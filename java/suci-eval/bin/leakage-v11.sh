#!/usr/bin/env bash
# Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
# Leakage v11 (S17 contract section 10, "Proof"; design S17_Leakage.md, "Leakage v11 design"), in one command:
#
#   suci-eval/bin/leakage-v11.sh [--gate] [result-folder]
#
# --gate is the quiet run: every timing measurement must start and end with the one-minute load at most 3 (it waits for that, up to an hour),
# no probe may end SHARED, and a machine whose load cannot be read is refused; without it, an overloaded machine (load above the physical
# cores, or SUCI_LEAKAGE_V11_MAX_LOAD) makes a timing result SHARED rather than a finding.
#
# Runs the v11 families against throwaway test databases and real servers: wall (every addressed door hidden against missing for a reader, a
# curator, a node administrator, the system administrator, an administrator with every administrative right and no content right, and an agent;
# every query door in twin worlds; a wall put up after the fact; a crossing at its end and as of inside it; insiders and walls asked about; the
# ripple across a wall; audit visibility; and the planted wall left out of one door's scope caught), breakglass (nothing before approval, READ
# only, never through a wall, not to a shredded, held or reviewed Edition, every read marked, nothing after the end, the grant's own doors, and
# the planted read through a wall and the planted unmarked line caught), hold (a held card destroyed or expired by no path, who may know, the
# release, and the planted destruction past card_held caught), certificate (no title, hash or reason in a certificate, its rows or the audit, and
# the planted citation caught), dsar (outside scope no count, position or word; the reviewer; the oracle; the page; the subject at rest; and the
# planted reviewer's page caught), erasure (nothing left in text, derived data, vectors, the lake or the logs, and three planted residues caught),
# review (REVIEW-held content invisible before approval, and the planted early publication caught) and timing (the probes of design section 7 by
# the order-balanced paired shift of the medians within max(0.5 ms, 2%), K-S beside it, t4d recorded only, and the planted shift of twice the
# gate), and joins their parts into one machine-readable result: <result-folder>/leakage-v11.json (default java/suci-app/target/leakage-v11),
# with leakage-v11.md beside it. Its verdict is PASS only when every family ran, there are no findings or errors, every control each family
# names fired (rule 6) and no timing probe was left undecided; SHARED when the only thing missing is a timing judgement the loaded machine
# refused, the planted shift of twice the gate was found, and every one-sided SHARED probe has its own LIMITS line (leakage-v11:<key> in
# docs/LIMITS.md, or SUCI_LEAKAGE_V11_LIMITS); otherwise such a run is VOID (S16 ruling 6), not a pass.
# Exit status: 0 pass, 1 fail, 2 not run, 3 shared (repeat on a quieter machine), 4 void. It is read from <result-folder>/leakage-v11.verdict,
# the one word LeakageV11.join writes (PASS, FAIL, SHARED, VOID or NOTRUN), and from nothing else: the JSON holds each timing probe's own
# probeVerdict, which a text search would take for the run's.
#
# The correctness cases of design section 10 are not leakage probes and are not in this verdict, but the script runs them after it and names
# them beside it: S17CorrectnessServerTest (suci-app), HoldRaceTest and DestroyKillTest (suci-records), their outcome written as one word (PASS
# or FAIL) to <result-folder>/correctness.result. A run whose verdict is PASS but whose correctness cases fail exits 1.
#
# Needs the test PostgreSQL (SUCI_TEST_DB_URL, default localhost:55432), Java 25 (JAVA_HOME), and the offline Maven repository (MAVEN_REPO,
# default ~/suci-bench-scratch/lake-m2). Its temporary files go to ~/suci-bench-scratch/tmp/leakage-v11 and are removed after. Uses heavy.sh
# when it is there.
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
JAVA_DIR="$(cd "$HERE/../.." && pwd)"
REPO_DIR="$(cd "$JAVA_DIR/.." && pwd)"
if [ "${1:-}" = "--gate" ]; then
  export SUCI_LEAKAGE_V11_GATE=true
  shift
fi
OUT="${1:-$JAVA_DIR/suci-app/target/leakage-v11}"
mkdir -p "$OUT" && OUT="$(cd "$OUT" && pwd)"
rm -f "$OUT"/part-*.json "$OUT"/leakage-v11.json "$OUT"/leakage-v11.md "$OUT"/leakage-v11.verdict
export SUCI_LEAKAGE_V11_DIR="$OUT"
if [ -z "${SUCI_LEAKAGE_V11_LIMITS:-}" ] && [ -f "$REPO_DIR/docs/LIMITS.md" ]; then
  export SUCI_LEAKAGE_V11_LIMITS="$REPO_DIR/docs/LIMITS.md"
fi
export SUCI_TEST_DB_URL="${SUCI_TEST_DB_URL:-jdbc:postgresql://localhost:55432/postgres}"
export SUCI_TEST_DB_USER="${SUCI_TEST_DB_USER:-postgres}"
export SUCI_TEST_DB_PASSWORD="${SUCI_TEST_DB_PASSWORD:-t}"
REPO="${MAVEN_REPO:-$HOME/suci-bench-scratch/lake-m2}"
TMP="$HOME/suci-bench-scratch/tmp/leakage-v11"
mkdir -p "$TMP"
HEAVY=()
# about twenty-five timing probes of up to three measurements of 2 x 700 requests each, and six pairs of servers: past heavy.sh's 30 minutes
export HEAVY_TIMEOUT="${HEAVY_TIMEOUT:-360m}"
[ -x "$HOME/.cache/drishti-lanes/heavy.sh" ] && HEAVY=("$HOME/.cache/drishti-lanes/heavy.sh")
cd "$JAVA_DIR"
TMPDIR="$TMP" "${HEAVY[@]}" ./mvnw -q -o -Dmaven.repo.local="$REPO" -Djava.io.tmpdir="$TMP" -Dspring.test.context.cache.maxSize=4 -pl suci-app -am test \
  -Dtest='LeakageV11*,V11TimingTest' -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.test.failure.ignore=true
# the correctness cases of design section 10, beside the verdict (not in it)
rm -f "$OUT/correctness.result"
if TMPDIR="$TMP" "${HEAVY[@]}" ./mvnw -q -o -Dmaven.repo.local="$REPO" -Djava.io.tmpdir="$TMP" -pl suci-app,suci-records -am test \
    -Dtest='S17CorrectnessServerTest,HoldRaceTest,DestroyKillTest' -Dsurefire.failIfNoSpecifiedTests=false; then
  echo PASS > "$OUT/correctness.result"
else
  echo FAIL > "$OUT/correctness.result"
fi
CORRECT="$(tr -d '[:space:]' < "$OUT/correctness.result")"
echo "leakage-v11: correctness cases (S17CorrectnessServerTest, HoldRaceTest, DestroyKillTest): $CORRECT"
rm -rf "$TMP"
if [ ! -f "$OUT/leakage-v11.verdict" ] || [ ! -f "$OUT/leakage-v11.json" ]; then
  echo "leakage-v11: no result was written to $OUT: the run did not start." >&2
  exit 2
fi
cat "$OUT/leakage-v11.md"
VERDICT="$(tr -d '[:space:]' < "$OUT/leakage-v11.verdict")"
case "$VERDICT" in
  PASS)
    if [ "$CORRECT" != "PASS" ]; then
      echo "leakage-v11: the verdict is PASS, but the correctness cases failed: S17CorrectnessServerTest, HoldRaceTest, DestroyKillTest ($OUT/correctness.result)." >&2
      exit 1
    fi
    echo "leakage-v11: pass: $OUT/leakage-v11.json"
    exit 0 ;;
  SHARED)
    echo "leakage-v11: the machine was too loaded to judge every timing probe; repeat the run on a quieter machine ($OUT/leakage-v11.json)." >&2
    exit 3 ;;
  VOID)
    echo "leakage-v11: void, not a pass: the planted shift of twice the gate went unseen, or a one-sided SHARED probe has no LIMITS line ($OUT/leakage-v11.json)." >&2
    exit 4 ;;
  NOTRUN)
    echo "leakage-v11: not run: no family wrote a part ($OUT/leakage-v11.json)." >&2
    exit 2 ;;
  FAIL)
    echo "leakage-v11: fail: $OUT/leakage-v11.json" >&2
    exit 1 ;;
  *)
    echo "leakage-v11: fail: the verdict file holds '$VERDICT', which is no verdict ($OUT/leakage-v11.verdict)." >&2
    exit 1 ;;
esac
