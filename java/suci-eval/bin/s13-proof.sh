#!/usr/bin/env bash
# Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
# The Shelves proof (S13 contract sections 8 and 9 item 4), in one command:
#
#   suci-eval/bin/s13-proof.sh [result-folder]
#
# Runs ShelfProofTest (suci-shelves) against throwaway test databases, each built from the one schema file and dropped after:
#   - the differential: random publishes, holds, releases, quarantines, shreds, moves and rule changes; PgShelves members byte-equal to the
#     reference model at every settle point, never a leak between them, never a mix across a rule change;
#   - 50 kill -9s of a backfill child JVM mid-batch: it resumes from its cursor, is never given up, and ends as a clean run;
#   - the matcher never skips: out-of-order commits from four publishers, its node killed halfway and the lease taken over.
# Figures (backfill time, matcher lag) go to <result-folder>/s13-proof-figures.txt (default java/suci-shelves/target/s13-proof). They are
# recorded only and never decide the exit status. Exit status: 0 pass, 1 fail, 2 not run.
#
# Knobs, passed through to the tests: SUCI_PROOF_SEED (a failure names its seed), SUCI_PROOF_OPS (600), SUCI_PROOF_KILLS (50),
# SUCI_PROOF_MATCHER_EDITIONS (1,200), SUCI_PROOF_FIGURE_CARDS (20,000).
# Needs the test PostgreSQL (SUCI_TEST_DB_URL, default localhost:55432), Java 25 (JAVA_HOME), and the offline Maven repository (MAVEN_REPO,
# default ~/suci-bench-scratch/lake-m2). Uses heavy.sh when it is there.
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
JAVA_DIR="$(cd "$HERE/../.." && pwd)"
OUT="${1:-$JAVA_DIR/suci-shelves/target/s13-proof}"
mkdir -p "$OUT" && OUT="$(cd "$OUT" && pwd)"
FIGURES="$OUT/s13-proof-figures.txt"
rm -f "$FIGURES"
export SUCI_PROOF_FIGURES="$FIGURES"
export SUCI_TEST_DB_URL="${SUCI_TEST_DB_URL:-jdbc:postgresql://localhost:55432/postgres}"
export SUCI_TEST_DB_USER="${SUCI_TEST_DB_USER:-postgres}"
export SUCI_TEST_DB_PASSWORD="${SUCI_TEST_DB_PASSWORD:-t}"
REPO="${MAVEN_REPO:-$HOME/suci-bench-scratch/lake-m2}"
TMP="$JAVA_DIR/build-tmp-s13-proof"
mkdir -p "$TMP"
HEAVY=()
[ -x "$HOME/.cache/drishti-lanes/heavy.sh" ] && HEAVY=("$HOME/.cache/drishti-lanes/heavy.sh")
cd "$JAVA_DIR"
TMPDIR="$TMP" "${HEAVY[@]}" ./mvnw -q -o -Dmaven.repo.local="$REPO" -Djava.io.tmpdir="$TMP" -pl suci-shelves -am test \
  -Dtest='ShelfProofTest' -Dsurefire.failIfNoSpecifiedTests=false
STATUS=$?
rm -rf "$TMP"
# four figure lines, one a test: fewer means a test was skipped (no test database) or never started
if [ ! -f "$FIGURES" ] || [ "$(grep -c '^FIGURE shelf\.' "$FIGURES")" -lt 4 ]; then
  [ -f "$FIGURES" ] && cat "$FIGURES"
  if [ "$STATUS" -ne 0 ]; then
    echo "s13-proof: fail: the Maven run ended with status $STATUS before every test had run." >&2
    exit 1
  fi
  echo "s13-proof: not run: the tests were skipped; is SUCI_TEST_DB_URL reachable?" >&2
  exit 2
fi
cat "$FIGURES"
if [ "$STATUS" -ne 0 ]; then
  echo "s13-proof: fail: see the surefire reports in $JAVA_DIR/suci-shelves/target/surefire-reports." >&2
  exit 1
fi
echo "s13-proof: pass: $FIGURES"
exit 0
