#!/usr/bin/env bash
# Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
# suci-eval bench (Sprint 10, section 6): a synthetic bank KG in a PostgreSQL database of its own, loaded, read through SQL and the Graph Lens, and
# dropped again. Writes the figures as JSON. Run under heavy.sh and nice; a disk guard stops it below --min-free-gb (default 40) and cleans up.
#
#   suci-eval/bin/bench.sh --small --out ~/suci-bench-scratch/bench-small.json
#   suci-eval/bin/bench.sh --vertices 1000000 --quads 4000000 --editions 10000 --wings 100 --out ~/suci-bench-scratch/bench-1m.json
#   suci-eval/bin/bench.sh --out ~/suci-bench-scratch/bench-10m.json       # 10M vertices, ~40M quads, 100k Editions, 1,000 Wings
#   suci-eval/bin/bench.sh --search --db-url jdbc:postgresql://localhost:15499/postgres --stages 1000000,3000000,10000000 --minutes 130
#       search at scale (S11, contract section 9): runs suci-app's SearchBenchRun (the search code is package-private there); a bench container of
#       suci-platform/postgres:17 with shared_buffers 12GB; writes ~/suci-bench-scratch/s11-bench/search-bench.json unless --out is given.
#       S11 speed options: --clients 8,24 (one run per count; as of and the route sweep at the first) --queries 400 (per cell) --asof-queries 60
#       --recall-queries 50 (exact: re-rank 400 and 1,000; index routes: ef_search 200, 400, 800) --sweep-queries 40 (each route forced per
#       class) --embed-endpoint host:port (a running worker: the query embedding apart and a fused end-to-end row; without it, not measured).
#       --profile N: the time split (cover and count, lanes, padding, confirm) and auto_explain plans of N single searches a class; add
#       --measure 1 to run the sweep after it on the same load. Per class the routes block gives the cover's keys and its time.
#       R2 routes: the index routes (words stop, unfiltered HNSW) only for a reader of every Library whole; every carved class takes words
#       scope and meaning exact, and one over 2,000,000 passages is refused and reported "refused" (routes, cells, recall, sweep).
#       --leakage N: leakage v5 on a copy of the database with the largest plants, the carved routes timed in both worlds interleaved,
#       N a world; the gate is the same non-empty answers and a median shift under max(0.5 ms, 2%).
#
# The database is the test PostgreSQL (SUCI_TEST_DB_URL, SUCI_TEST_DB_USER, SUCI_TEST_DB_PASSWORD, default localhost:55432). Maven runs offline from
# MAVEN_REPO (default ~/suci-bench-scratch/lake-m2). The JVM heap is BENCH_HEAP (default 16g); the Lens keeps its edges off-heap.
# Java is SUCI_JAVA_HOME (default /usr/lib/jvm/java-25-openjdk-amd64). The bench is Linux-only by design (bash, nice, heavy.sh, a bench
# container); on Windows run single test classes with mvnw.cmd instead (docs/WINDOWS.md).
# Check the machine first: free -g, df -h ~, uptime, and run a 1M-vertex run to estimate the database size (sizesAtEnd.databaseGb in the JSON).
set -euo pipefail
HERE="$(cd "$(dirname "$0")/../.." && pwd)"            # the java/ folder
cd "$HERE"
mkdir -p build-tmp
export JAVA_HOME="${SUCI_JAVA_HOME:-/usr/lib/jvm/java-25-openjdk-amd64}"
export TMPDIR="$HERE/build-tmp"
export JAVA_TOOL_OPTIONS="-Xmx${BENCH_HEAP:-16g} ${JAVA_TOOL_OPTIONS:-}"
export SUCI_TEST_DB_URL="${SUCI_TEST_DB_URL:-jdbc:postgresql://localhost:55432/postgres}"
export SUCI_TEST_DB_USER="${SUCI_TEST_DB_USER:-postgres}"
export SUCI_TEST_DB_PASSWORD="${SUCI_TEST_DB_PASSWORD:-t}"
HEAVY="${HEAVY:-$HOME/.cache/drishti-lanes/heavy.sh}"
MODULE=suci-eval; TEST=BenchRun
case " $* " in *" --search "*) MODULE=suci-app; TEST=SearchBenchRun ;; esac
HEAVY_TIMEOUT="${HEAVY_TIMEOUT:-8h}" exec "$HEAVY" nice -n 10 ./mvnw -q -o -Dmaven.repo.local="${MAVEN_REPO:-$HOME/suci-bench-scratch/lake-m2}" \
  -pl "$MODULE" -am test -Dtest="$TEST" -Dsurefire.failIfNoSpecifiedTests=false -Dsuci.bench.args="$*" -Djava.io.tmpdir="$TMPDIR"
