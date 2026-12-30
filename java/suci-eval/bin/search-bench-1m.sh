#!/usr/bin/env bash
# Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
# The R2 search run at 10k passages (S12 contract section 4a items 3 to 6, section 6 item 2; owner decision 2026-12-29), in one command:
# (the name keeps "1m": the gate reads search-bench-1m.json)
#
#   SUCI_TEST_MODELS_DIR=/path/to/suci-models suci-eval/bin/search-bench-1m.sh
#
# What it runs: bench.sh --search on one 10k stage, 8 concurrent searches, every class of section 6 item 2, the plans of single searches
# (--profile), each cell through the real server end to end (Card lookup, in-server query embedding, concept lane, audit line) and by its
# lanes alone, recall@10 on real in-server embeddings at ef_search 200, 400 and 800 (the server's ef_search set from it), as-of cells from 80
# to 8,000 documents (the cap set from them), the route sweep, and the leakage gate on two copied worlds for every route a carved reader can
# reach (words scope and stop, meaning exact and unfiltered, as of; with plan shapes and the planted-leak control; GIN-first words is refused
# in production and left for R3, so not timed). Under 100,000 passages the corpus shrinks with the stage (10,000 Editions, 8,000 documents,
# one passage each), so the classes keep their names but not their sizes: "30k" is about 288 passages, the whole Bank 8,000. 1M and 10M are
# stated limits from the S11/S12 analysis, not measured in R2; a larger run waits for a suitable host (R3).
#
# Needs (estimates): a bench PostgreSQL 17 with pgvector (SUCI_BENCH_DB_URL, default the S11 bench container on localhost:15499); 5 GB free
# under the scratch folder; about 8 GB of RAM available; time: a few minutes of embedding, then the sweeps (HEAVY_TIMEOUT 3h).
#
# A run that shared the machine is detected cell by cell (other processes' CPU, from /proc) and measured again; if cells stay shared the
# whole run is repeated (SUCI_BENCH_ATTEMPTS, default 2), and the script ends with status 3 if the last run still shared the machine.
# Figures: $SUCI_BENCH_SCRATCH/search-bench-1m.json (default ~/suci-bench-scratch/s12-bench), the verdict beside it (.verdict).
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
SCRATCH="${SUCI_BENCH_SCRATCH:-$HOME/suci-bench-scratch/s12-bench}"
OUT="$SCRATCH/search-bench-1m.json"
DB_URL="${SUCI_BENCH_DB_URL:-jdbc:postgresql://localhost:15499/postgres}"
MODELS="${SUCI_TEST_MODELS_DIR:-}"
ATTEMPTS="${SUCI_BENCH_ATTEMPTS:-2}"
if [ -z "$MODELS" ] || [ ! -f "$MODELS/multilingual-e5-small/pieces.json" ]; then
  echo "search-bench-1m: set SUCI_TEST_MODELS_DIR to the suci-models folder (it must hold multilingual-e5-small/pieces.json)." >&2
  exit 2
fi
mkdir -p "$SCRATCH"
FREE_GB=$(df -Pk "$SCRATCH" | awk 'NR==2 {print int($4 / 1048576)}')
AVAIL_GB=$(awk '/MemAvailable/ {print int($2 / 1048576)}' /proc/meminfo)
if [ "$FREE_GB" -lt 5 ]; then echo "search-bench-1m: $FREE_GB GB free under $SCRATCH, and the run needs 5 GB." >&2; exit 2; fi
if [ "$AVAIL_GB" -lt 8 ]; then echo "search-bench-1m: $AVAIL_GB GB of memory available, and the run needs about 8 GB." >&2; exit 2; fi
for attempt in $(seq 1 "$ATTEMPTS"); do
  echo "search-bench-1m: attempt $attempt of $ATTEMPTS at $(date -u +%FT%TZ); $(uptime)"
  rm -f "$OUT.verdict"
  BENCH_HEAP="${BENCH_HEAP:-4g}" HEAVY_TIMEOUT="${HEAVY_TIMEOUT:-3h}" SUCI_TEST_MODELS_DIR="$MODELS" "$HERE/bench.sh" --search --db-url "$DB_URL" --stages 10000 --clients 8 \
    --queries 400 --asof-queries 60 --recall-queries 50 --sweep-queries 40 --profile 10 --profile-classes whole,30k,agent,10%,deny-heavy --measure 1 \
    --leakage 400 --e2e 1 --vectors real --models-dir "$MODELS" --scratch "$SCRATCH" --out "$OUT" --minutes 170 --start-free-gb 5 --min-free-gb 3 \
    --maintenance-mem 1GB --max-foreign-cores 1.0 --repeat-shared 2 --quiet-wait-seconds 300 "$@" || { echo "search-bench-1m: the bench failed (see above)." >&2; exit 1; }
  VERDICT="$(cat "$OUT.verdict" 2>/dev/null || echo "MISSING")"
  echo "search-bench-1m: machine: $VERDICT"
  case "$VERDICT" in
    QUIET*) echo "search-bench-1m: done: $OUT"; exit 0 ;;
  esac
  [ "$attempt" -lt "$ATTEMPTS" ] && cp "$OUT" "$OUT.shared-$attempt" && sleep 1800
done
echo "search-bench-1m: the run shared the machine with other work every time; repeat it when the machine is quiet ($OUT)." >&2
exit 3
