#!/usr/bin/env bash
# Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
# The S14 bench (contract section 7), in one command: the Librarian on the bundled model through the real server.
#
#   suci-eval/bin/s14-bench.sh [result-folder] [options for the run]
#
# Phases (--phases latency,replay,kill,audit; all by default): latency p95 at the product's settings; 200 recorded answers replayed, and a
# changed template, passage or seed; asks killed mid-call and retried; 2,000 model answers audited by QuoteAudit. The stale-Edition count
# comes from the asks of the first three. Figures are recorded, never gating: <result-folder>/s14-bench.json (default
# ~/suci-bench-scratch/s14-bench/result), answers.jsonl, audit-report.json, and the LIMITS lines, which are also written between the
# s14-bench markers of docs/LIMITS.md. A phase run again on the same commit and hardware replaces only its own figures.
# Other options: --hardware <label_with_underscores> --threads N (default: the product's, half the cores) --latency-asks 40
# --replay-answers 200 --changed 10 --kills 3 --kill-after-ms 2000 --volumes 40 --passages 12 --short-passages 3; AUDIT_ITEMS (2100).
#
# Needs: PostgreSQL where the bench may create and drop its own database as a superuser (SUCI_BENCH_DB_URL, default localhost:55432;
# SUCI_TEST_DB_USER, SUCI_TEST_DB_PASSWORD), the models folder (SUCI_TEST_MODELS_DIR, default <repo>/models: the embedding model, the bundled
# model and runtime/), Java 25, python3, the offline Maven repository (MAVEN_REPO, default ~/suci-bench-scratch/lake-m2), about 8 GB of free
# memory (the kill phase runs two servers). Uses heavy.sh when it is there. Linux; on Windows use s14-bench.cmd.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
JAVA_DIR="$(cd "$HERE/../.." && pwd)"
REPO_DIR="$(cd "$JAVA_DIR/.." && pwd)"
SCRATCH="${SUCI_BENCH_SCRATCH:-$HOME/suci-bench-scratch/s14-bench}"
OUT="$SCRATCH/result"
if [ $# -gt 0 ] && [ "${1#--}" = "$1" ]; then OUT="$1"; shift; fi
mkdir -p "$OUT" "$SCRATCH/tmp"
OUT="$(cd "$OUT" && pwd)"
export JAVA_HOME="${SUCI_JAVA_HOME:-${JAVA_HOME:-/usr/lib/jvm/java-25-openjdk-amd64}}"
export TMPDIR="$SCRATCH/tmp"
export JAVA_TOOL_OPTIONS="-Xmx${BENCH_HEAP:-2g} ${JAVA_TOOL_OPTIONS:-}"
IMAGE="$(git -C "$REPO_DIR" rev-parse --short=12 HEAD 2>/dev/null || echo unknown)"
python3 -I "$JAVA_DIR/suci-eval/tools/generate_librarian_exam.py" --bench "${AUDIT_ITEMS:-2100}" --out "$OUT"
ARGS="--s14 --out $OUT --scratch $SCRATCH --image $IMAGE --limits $REPO_DIR/docs/LIMITS.md"
ARGS="$ARGS --models-dir ${SUCI_TEST_MODELS_DIR:-$REPO_DIR/models} --db-url ${SUCI_BENCH_DB_URL:-jdbc:postgresql://localhost:55432/postgres}"
ARGS="$ARGS --db-user ${SUCI_TEST_DB_USER:-postgres}"
export SUCI_TEST_DB_PASSWORD="${SUCI_TEST_DB_PASSWORD:-t}"
HEAVY=()
export HEAVY_TIMEOUT="${HEAVY_TIMEOUT:-30h}"
[ -x "$HOME/.cache/drishti-lanes/heavy.sh" ] && HEAVY=("$HOME/.cache/drishti-lanes/heavy.sh")
cd "$JAVA_DIR"
"${HEAVY[@]}" ./mvnw -q -o -Dmaven.repo.local="${MAVEN_REPO:-$HOME/suci-bench-scratch/lake-m2}" -Djava.io.tmpdir="$TMPDIR" -pl suci-app -am test \
  -Dtest=LibrarianBenchRun -Dsurefire.failIfNoSpecifiedTests=false -Dsuci.bench.args="$ARGS $*"
[ -f "$OUT/s14-bench.json" ] || { echo "s14-bench: no figures were written to $OUT: the run did not start." >&2; exit 2; }
cat "$OUT/s14-bench.limits.md"
echo "s14-bench: figures in $OUT/s14-bench.json"
