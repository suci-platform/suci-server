#!/usr/bin/env bash
# Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
# Leakage v9 (S15 contract section 7, "Proof"), in one command:
#
#   suci-eval/bin/leakage-v9.sh [--gate] [result-folder]
#
# --gate is the quiet run, due before the pilot bank (S18): every timing measurement must start and end with the one-minute load at most 3 (it waits for
# that), no probe may end SHARED, and a machine whose load cannot be read is refused; without it, an overloaded machine (load above the physical
# cores, or SUCI_LEAKAGE_V9_MAX_LOAD) makes a timing result SHARED rather than a finding.
#
# Runs the v9 families against throwaway test databases and loopback fakes of the hosted embedder and the Messages API, which record exactly what
# would leave the host (embedding: no sealed, personal-data or kept-inside passage or title, no principal, path, chunk id or Call Number, the query
# only to the configured embedder, the Librarian's question nowhere, a narrowing at once, a 307 refused, an echoing error and the keys stored
# nowhere, plain http off this host refused at start, and the planted residency lie caught; llm: the same at the gateway in front of the Messages
# API, ANSWER refused off the host, and the policy check bypassed as its control; routes: one 404 for a hidden node on the policy and re-embed
# doors, status and "meaning partial" alike for readers and an administrator who cannot see, SearchRoutesLeakageTest, and the plan shape at 384
# and 1024; timing: t1 to t4 by the order-balanced paired shift of the medians within max(0.5 ms, 2%), K-S beside it, and the planted shift of
# twice the gate) and joins their parts into one machine-readable result:
# <result-folder>/leakage-v9.json (default java/suci-app/target/leakage-v9), with leakage-v9.md beside it. Its verdict is PASS only when every
# family ran, there are no findings or errors, every family's control fired and no timing probe was left undecided; SHARED when the only thing
# missing is a timing judgement the loaded machine refused, the planted shift of twice the gate was found, and every one-sided SHARED probe has
# its own LIMITS line (leakage-v9:<key> in docs/LIMITS.md, or SUCI_LEAKAGE_V9_LIMITS); otherwise such a run is VOID (S16 ruling 6), not a pass.
# Exit status: 0 pass, 1 fail, 2 not run, 3 shared (repeat on a quieter machine before the pilot bank), 4 void. It is read from
# <result-folder>/leakage-v9.verdict, the one word LeakageV9.join writes (PASS, FAIL, SHARED, VOID or NOTRUN), and from nothing else: the JSON
# holds each timing probe's own probeVerdict, which a text search would take for the run's.
#
# Needs the test PostgreSQL (SUCI_TEST_DB_URL, default localhost:55432), Java 25 (JAVA_HOME), and the offline Maven repository (MAVEN_REPO,
# default ~/suci-bench-scratch/lake-m2). Its temporary files go to ~/suci-bench-scratch/tmp/leakage-v9 and are removed after. Uses heavy.sh
# when it is there.
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
JAVA_DIR="$(cd "$HERE/../.." && pwd)"
REPO_DIR="$(cd "$JAVA_DIR/.." && pwd)"
if [ "${1:-}" = "--gate" ]; then
  export SUCI_LEAKAGE_V9_GATE=true
  shift
fi
OUT="${1:-$JAVA_DIR/suci-app/target/leakage-v9}"
mkdir -p "$OUT" && OUT="$(cd "$OUT" && pwd)"
rm -f "$OUT"/part-*.json "$OUT"/leakage-v9.json "$OUT"/leakage-v9.md "$OUT"/leakage-v9.verdict
export SUCI_LEAKAGE_V9_DIR="$OUT"
if [ -z "${SUCI_LEAKAGE_V9_LIMITS:-}" ] && [ -f "$REPO_DIR/docs/LIMITS.md" ]; then
  export SUCI_LEAKAGE_V9_LIMITS="$REPO_DIR/docs/LIMITS.md"
fi
export SUCI_TEST_DB_URL="${SUCI_TEST_DB_URL:-jdbc:postgresql://localhost:55432/postgres}"
export SUCI_TEST_DB_USER="${SUCI_TEST_DB_USER:-postgres}"
export SUCI_TEST_DB_PASSWORD="${SUCI_TEST_DB_PASSWORD:-t}"
REPO="${MAVEN_REPO:-$HOME/suci-bench-scratch/lake-m2}"
TMP="$HOME/suci-bench-scratch/tmp/leakage-v9"
mkdir -p "$TMP"
HEAVY=()
# five timing probes of up to three measurements of 2 x 700 requests each, t1's two servers and their backlog: past heavy.sh's 30 minutes
export HEAVY_TIMEOUT="${HEAVY_TIMEOUT:-240m}"
[ -x "$HOME/.cache/drishti-lanes/heavy.sh" ] && HEAVY=("$HOME/.cache/drishti-lanes/heavy.sh")
cd "$JAVA_DIR"
TMPDIR="$TMP" "${HEAVY[@]}" ./mvnw -q -o -Dmaven.repo.local="$REPO" -Djava.io.tmpdir="$TMP" -Dspring.test.context.cache.maxSize=4 -pl suci-app -am test \
  -Dtest='LeakageV9*,V9TimingTest' -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.test.failure.ignore=true
rm -rf "$TMP"
if [ ! -f "$OUT/leakage-v9.verdict" ] || [ ! -f "$OUT/leakage-v9.json" ]; then
  echo "leakage-v9: no result was written to $OUT: the run did not start." >&2
  exit 2
fi
cat "$OUT/leakage-v9.md"
VERDICT="$(tr -d '[:space:]' < "$OUT/leakage-v9.verdict")"
case "$VERDICT" in
  PASS)
    echo "leakage-v9: pass: $OUT/leakage-v9.json"
    exit 0 ;;
  SHARED)
    echo "leakage-v9: the machine was too loaded to judge every timing probe; repeat the run on a quieter machine ($OUT/leakage-v9.json)." >&2
    exit 3 ;;
  VOID)
    echo "leakage-v9: void, not a pass: the planted shift of twice the gate went unseen, or a one-sided SHARED probe has no LIMITS line ($OUT/leakage-v9.json)." >&2
    exit 4 ;;
  NOTRUN)
    echo "leakage-v9: not run: no family wrote a part ($OUT/leakage-v9.json)." >&2
    exit 2 ;;
  FAIL)
    echo "leakage-v9: fail: $OUT/leakage-v9.json" >&2
    exit 1 ;;
  *)
    echo "leakage-v9: fail: the verdict file holds '$VERDICT', which is no verdict ($OUT/leakage-v9.verdict)." >&2
    exit 1 ;;
esac
