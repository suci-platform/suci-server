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
#       Options: --clients 8 (one run per count; as of and the route sweep at the first) --queries 400 (per cell) --asof-queries 60
#       --recall-queries 50 (exact: re-rank 400 and 1,000; index route: ef_search 200, 400, 800, counted by ties) --sweep-queries 40 (each route
#       forced per class: words gin, words scope, meaning exact; words stop, meaning unfiltered for the reader of every Library).
#       --profile N: the time split and auto_explain plans of N single searches a class (--profile-classes); add --measure 1 to measure after it.
#       --leakage N: leakage on two copies of the database (control and planted), every route a carved reader can reach (the cover, words gin,
#       words scope, meaning exact) timed in both worlds interleaved, N a world; the gate is the same non-empty answers and an order-balanced
#       paired shift within max(0.5 ms, 2%).
#       S12 (contract section 4a): --e2e 1 (default) starts the real server on the bench database (--models-dir or SUCI_TEST_MODELS_DIR: the
#       suci-models folder) and times LibrarySearch.search itself, with the Card lookup, the in-server query embedding, the concept lane and the
#       audit line inside, beside the lanes alone; --vectors real embeds every passage in-server (cached in --vector-cache, default
#       <scratch>/s12-vectors, so a repeat reads them back), else synthetic; --gin-first 1 times GIN-first words in the cells (off by default, as in
#       the server; the leakage run and the route sweep time both words routes either way). The run sets
#       suci.search.ef-search from recall (the server is restarted with it before anything is timed) and suci.search.as-of-most-documents from
#       the as-of cells (the largest count with fused p95 under 3 s), both written under settingsFromThisRun. Every cell records who else used
#       the machine (--max-foreign-cores 1.0: more on average and the cell waits --quiet-wait-seconds 300 and is measured again, up to
#       --repeat-shared 2 times); <out>.verdict is QUIET or SHARED with the cells. search-bench-1m.sh is the one command for the R2 1M run.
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
