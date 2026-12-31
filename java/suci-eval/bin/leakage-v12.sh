#!/usr/bin/env bash
# Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
# Leakage v12 (S18 contract section 7, ruling 9): leakage v11 and one family more, pilot, in one command:
#
#   suci-eval/bin/leakage-v12.sh [--gate] [result-folder]
#
# Runs every class of leakage v11 (read leakage-v11.sh for its families, its timing gate and --gate) and the pilot family's class,
# LeakageV12PilotServerTest: a demo account against an installation where suci.demo is off and the production profile with it on; no
# published password answers, and sign-ins.txt owner-only with its content in no log, audit line or page; every tour page as each of the
# people, with no title, count or name outside that person's scope; the kit's manifest and logs with no passage text; pilot remove leaving
# nothing; and the planted leak, a tour stop that fetches as the wrong person, caught. Every part is joined into one result by v11's rules:
# <result-folder>/leakage-v12.json (default java/suci-app/target/leakage-v12), with leakage-v12.md beside it and v11's own result in
# <result-folder>/v11. A one-sided SHARED probe needs its LIMITS line, leakage-v12:<key> or leakage-v11:<key>.
# Exit status: 0 pass, 1 fail, 2 not run, 3 shared, 4 void, read from <result-folder>/leakage-v12.verdict (one word) and nothing else.
#
# The correctness cases run after it, beside the verdict (S17CorrectnessServerTest, HoldRaceTest, DestroyKillTest), into correctness.result;
# a PASS verdict with failed correctness cases exits 1. Needs what leakage-v11.sh needs; temporary files go to
# ~/suci-bench-scratch/tmp/leakage-v12 and are removed after. Uses heavy.sh when it is there.
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
JAVA_DIR="$(cd "$HERE/../.." && pwd)"
REPO_DIR="$(cd "$JAVA_DIR/.." && pwd)"
if [ "${1:-}" = "--gate" ]; then
  export SUCI_LEAKAGE_V11_GATE=true
  shift
fi
OUT="${1:-$JAVA_DIR/suci-app/target/leakage-v12}"
mkdir -p "$OUT/v11" && OUT="$(cd "$OUT" && pwd)"
rm -f "$OUT"/part-*.json "$OUT"/leakage-v12.json "$OUT"/leakage-v12.md "$OUT"/leakage-v12.verdict
rm -f "$OUT"/v11/part-*.json "$OUT"/v11/leakage-v11.json "$OUT"/v11/leakage-v11.md "$OUT"/v11/leakage-v11.verdict
export SUCI_LEAKAGE_V12_DIR="$OUT"
export SUCI_LEAKAGE_V11_DIR="$OUT/v11"
if [ -f "$REPO_DIR/docs/LIMITS.md" ]; then
  [ -z "${SUCI_LEAKAGE_V12_LIMITS:-}" ] && export SUCI_LEAKAGE_V12_LIMITS="$REPO_DIR/docs/LIMITS.md"
  [ -z "${SUCI_LEAKAGE_V11_LIMITS:-}" ] && export SUCI_LEAKAGE_V11_LIMITS="$REPO_DIR/docs/LIMITS.md"
fi
export SUCI_TEST_DB_URL="${SUCI_TEST_DB_URL:-jdbc:postgresql://localhost:55432/postgres}"
export SUCI_TEST_DB_USER="${SUCI_TEST_DB_USER:-postgres}"
export SUCI_TEST_DB_PASSWORD="${SUCI_TEST_DB_PASSWORD:-t}"
REPO="${MAVEN_REPO:-$HOME/suci-bench-scratch/lake-m2}"
TMP="$HOME/suci-bench-scratch/tmp/leakage-v12"
mkdir -p "$TMP"
HEAVY=()
export HEAVY_TIMEOUT="${HEAVY_TIMEOUT:-400m}"
[ -x "$HOME/.cache/drishti-lanes/heavy.sh" ] && HEAVY=("$HOME/.cache/drishti-lanes/heavy.sh")
cd "$JAVA_DIR"
TMPDIR="$TMP" "${HEAVY[@]}" ./mvnw -q -o -Dmaven.repo.local="$REPO" -Djava.io.tmpdir="$TMP" -Dspring.test.context.cache.maxSize=4 -pl suci-app -am test \
  -Dtest='LeakageV11*,V11TimingTest,LeakageV12*' -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.test.failure.ignore=true
rm -f "$OUT/correctness.result"
if TMPDIR="$TMP" "${HEAVY[@]}" ./mvnw -q -o -Dmaven.repo.local="$REPO" -Djava.io.tmpdir="$TMP" -pl suci-app,suci-records -am test \
    -Dtest='S17CorrectnessServerTest,HoldRaceTest,DestroyKillTest' -Dsurefire.failIfNoSpecifiedTests=false; then
  echo PASS > "$OUT/correctness.result"
else
  echo FAIL > "$OUT/correctness.result"
fi
CORRECT="$(tr -d '[:space:]' < "$OUT/correctness.result")"
echo "leakage-v12: correctness cases (S17CorrectnessServerTest, HoldRaceTest, DestroyKillTest): $CORRECT"
rm -rf "$TMP"
if [ ! -f "$OUT/leakage-v12.verdict" ] || [ ! -f "$OUT/leakage-v12.json" ]; then
  echo "leakage-v12: no result was written to $OUT: the run did not start." >&2
  exit 2
fi
cat "$OUT/leakage-v12.md"
VERDICT="$(tr -d '[:space:]' < "$OUT/leakage-v12.verdict")"
case "$VERDICT" in
  PASS)
    if [ "$CORRECT" != "PASS" ]; then
      echo "leakage-v12: the verdict is PASS, but the correctness cases failed ($OUT/correctness.result)." >&2
      exit 1
    fi
    echo "leakage-v12: pass: $OUT/leakage-v12.json"
    exit 0 ;;
  SHARED)
    echo "leakage-v12: the machine was too loaded to judge every timing probe; repeat the run on a quieter machine ($OUT/leakage-v12.json)." >&2
    exit 3 ;;
  VOID)
    echo "leakage-v12: void, not a pass: the planted shift of twice the gate went unseen, or a one-sided SHARED probe has no LIMITS line ($OUT/leakage-v12.json)." >&2
    exit 4 ;;
  NOTRUN)
    echo "leakage-v12: not run: no family wrote a part ($OUT/leakage-v12.json)." >&2
    exit 2 ;;
  FAIL)
    echo "leakage-v12: fail: $OUT/leakage-v12.json" >&2
    exit 1 ;;
  *)
    echo "leakage-v12: fail: the verdict file holds '$VERDICT', which is no verdict ($OUT/leakage-v12.verdict)." >&2
    exit 1 ;;
esac
