#!/usr/bin/env bash
# Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
# The R2 gate (S12 contract section 6), in one command: runs the checks and writes the gate report as a signed Library Exam report.
#
#   suci-eval/bin/r2-gate.sh --exam-evidence DIR [options]
#
# Steps (--steps, comma-separated; default all, in this order). Each step runs on fresh test databases built from the full schema file
# (SchemaFile, which is db/suci-schema.sql; every part records its SHA-256 and the report checks it against the file):
#   leakage      item 1: leakage-v6.sh into <out>/leakage (or --leakage-dir DIR: read an earlier result and run nothing)
#   fresh        items 3 and 6: R2GateDeterminismTest (Tier 1 and Tier 2 through the exam's determinism check, 4 and 8 workers) and
#                R2GateModelsServerTest (every model in models.lock has a matching shipped card, approved with its signed exam report from
#                --exam-evidence; any other folder under models/ is held; a swap without a card is refused)
#   feed         item 4: R2GateFeedServerTest over --feed-positions positions (default 1,000,000; about 30 to 60 minutes)
#   conformance  item 5: the conformance kits (PostgreSQL, the sparql plugin, Fuseki) and leakage suites; their reports go to <out>/conformance
#   tests        item 7, only with --run-tests: full Maven verify, then pytest in suci-ui, suci-ml and suci-testdata (exit codes and JUnit XML
#                into <out>/builds); without it, give the results with --maven-verify, --console-pytest, --ml-pytest, --testdata-pytest
#                (each an exit code, a file holding one, or a JUnit XML report)
#   search       item 2, by test: SearchGateServerTest (the real embedding model: recall of the index route, 8 searches at once), the search
#                routes' leakage tests, SearchLimitsTest and AsOfReplayTest; their reports go to <out>/search. No bench is run or read.
#   report       all items: reads what the steps left and the signed search exam report (in --exam-evidence), checks LIMITS, SIZING and
#                CHANGELOG, lists what tests left behind
#                (databases on both test servers, test buckets, Docker volumes), and writes <out>/report.json, report.md, report.sig.json
#
# Options: --out DIR (default java/suci-eval/target/r2-gate)  --tier2-endpoint HOST:PORT (suci-ml; without it item 3 fails)
#   --tier2-labels person,organisation  --tier2-model-sha256 HEX  --exam-evidence DIR (exam reports and report.sig.json, the
#   search-scenarios one among them)  --models-lock FILE (default <platform>/suci-ml/models/models.lock)
#   --feed-hold-ms 10000  --min-feed-positions N (what the report requires; default 1,000,000)  --key-file FILE (default <out>/gate-signing.key)
#   --leakage-dir DIR  --run-tests  --steps LIST
# The report verifies with: bin/suci-eval exam verify --report <out>/report.json --signature <out>/report.sig.json
# Exit status: 0 every item passed, 1 an item failed or did not run, 2 the gate could not run.
# Needs the test PostgreSQL servers (SUCI_TEST_DB_URL, SUCI_TEST_RELAY_DB_URL), SUCI_TEST_S3_* for the bucket check, Java 25 (SUCI_JAVA_HOME), the offline Maven
# repository (MAVEN_REPO, default ~/suci-bench-scratch/lake-m2). Uses heavy.sh when it is there.
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
JAVA_DIR="$(cd "$HERE/../.." && pwd)"
REPO="$(cd "$JAVA_DIR/.." && pwd)"
PLATFORM="${SUCI_PLATFORM_DIR:-}"
if [ -z "$PLATFORM" ]; then
  for p in "$REPO/.." "$HOME/IdeaProjects/suchi-platform"; do [ -d "$p/suci-ml" ] && PLATFORM="$(cd "$p" && pwd)" && break; done
fi
OUT="$JAVA_DIR/suci-eval/target/r2-gate"; LEAKAGE_DIR=""; FEED_POSITIONS=1000000; FEED_HOLD_MS=10000; MIN_FEED=1000000
TIER2=""; TIER2_LABELS="person,organisation"; TIER2_SHA=""; EVIDENCE=""; MODELS_LOCK=""; KEY_FILE=""; RUN_TESTS=0
STEPS="leakage,fresh,feed,conformance,search,tests,report"
declare -A BUILD=( [maven-verify]="" [console-pytest]="" [ml-pytest]="" [testdata-pytest]="" )
[ -n "$PLATFORM" ] && [ -f "$PLATFORM/suci-ml/models/models.lock" ] && MODELS_LOCK="$PLATFORM/suci-ml/models/models.lock"
while [ $# -gt 0 ]; do
  case "$1" in
    --run-tests) RUN_TESTS=1; shift; continue ;;
  esac
  [ $# -ge 2 ] || { echo "r2-gate: the option $1 needs a value." >&2; exit 2; }
  case "$1" in
    --out) OUT="$2" ;; --leakage-dir) LEAKAGE_DIR="$2" ;; --feed-positions) FEED_POSITIONS="$2" ;;
    --feed-hold-ms) FEED_HOLD_MS="$2" ;; --min-feed-positions) MIN_FEED="$2" ;; --tier2-endpoint) TIER2="$2" ;; --tier2-labels) TIER2_LABELS="$2" ;;
    --tier2-model-sha256) TIER2_SHA="$2" ;; --exam-evidence) EVIDENCE="$2" ;; --models-lock) MODELS_LOCK="$2" ;; --key-file) KEY_FILE="$2" ;;
    --steps) STEPS="$2" ;;
    --maven-verify|--console-pytest|--ml-pytest|--testdata-pytest) BUILD[${1#--}]="$2" ;;
    *) echo "r2-gate: there is no option $1." >&2; exit 2 ;;
  esac
  shift 2
done
mkdir -p "$OUT" && OUT="$(cd "$OUT" && pwd)"
export SUCI_TEST_DB_URL="${SUCI_TEST_DB_URL:-jdbc:postgresql://localhost:55432/postgres}"
export SUCI_TEST_DB_USER="${SUCI_TEST_DB_USER:-postgres}"
export SUCI_TEST_DB_PASSWORD="${SUCI_TEST_DB_PASSWORD:-t}"
export SUCI_TEST_RELAY_DB_URL="${SUCI_TEST_RELAY_DB_URL:-jdbc:postgresql://127.0.0.1:55433/postgres}"
export JAVA_HOME="${SUCI_JAVA_HOME:-/usr/lib/jvm/java-25-openjdk-amd64}"
M2="${MAVEN_REPO:-$HOME/suci-bench-scratch/lake-m2}"
TMP="$JAVA_DIR/build-tmp-r2-gate"
HEAVY=()
[ -x "$HOME/.cache/drishti-lanes/heavy.sh" ] && HEAVY=("$HOME/.cache/drishti-lanes/heavy.sh")
has() { case ",$STEPS," in *",$1,"*) return 0 ;; *) return 1 ;; esac; }
say() { echo "r2-gate: $* ($(date -u +%FT%TZ))"; }
# one Maven test run; failures are left to the report, which reads what the run wrote
mvn_test() {
  local modules="$1" tests="$2"; shift 2
  mkdir -p "$TMP"
  (cd "$JAVA_DIR" && TMPDIR="$TMP" "${HEAVY[@]}" nice -n 10 ./mvnw -q -o -Dmaven.repo.local="$M2" -Djava.io.tmpdir="$TMP" \
    -Dspring.test.context.cache.maxSize=4 -pl "$modules" -am test -Dtest="$tests" -Dsurefire.failIfNoSpecifiedTests=false \
    -Dmaven.test.failure.ignore=true "$@")
  local rc=$?
  rm -rf "$TMP"
  return $rc
}
mkdir -p "$OUT/parts" "$OUT/builds" "$OUT/cleanup"
LEAK="${LEAKAGE_DIR:-$OUT/leakage}"

if has leakage && [ -z "$LEAKAGE_DIR" ]; then
  say "item 1: leakage v6"
  "$HERE/leakage-v6.sh" "$OUT/leakage" || true
fi
if has fresh; then
  say "items 3 and 6: determinism and model cards"
  rm -f "$OUT/parts/determinism.json" "$OUT/parts/models.json"
  SUCI_R2_GATE_DIR="$OUT/parts" SUCI_R2_TIER2_ENDPOINT="$TIER2" SUCI_R2_TIER2_LABELS="$TIER2_LABELS" SUCI_R2_TIER2_MODEL_SHA256="$TIER2_SHA" \
    SUCI_R2_EXAM_EVIDENCE="$EVIDENCE" SUCI_R2_MODELS_LOCK="$MODELS_LOCK" mvn_test suci-app 'R2GateDeterminismTest,R2GateModelsServerTest' || true
fi
if has feed; then
  say "item 4: the feed over $FEED_POSITIONS positions"
  rm -f "$OUT/parts/feed.json"
  SUCI_R2_GATE_DIR="$OUT/parts" SUCI_R2_FEED_POSITIONS="$FEED_POSITIONS" SUCI_R2_FEED_HOLD_MS="$FEED_HOLD_MS" HEAVY_TIMEOUT="${HEAVY_TIMEOUT:-4h}" \
    mvn_test suci-app 'R2GateFeedServerTest' || true
fi
if has conformance; then
  say "item 5: conformance kits and leakage on PostgreSQL and the external store"
  MODS="suci-graph-kit suci-graph-pg suci-graph-sparql suci-app"
  for m in $MODS; do rm -rf "$JAVA_DIR/$m/target/surefire-reports"; done
  mvn_test suci-graph-kit,suci-graph-pg,suci-graph-sparql,suci-app '*ConformanceTest,SparqlLeakageTest,FusekiLeakageTest,GraphLeakageServerTest' || true
  rm -rf "$OUT/conformance" && mkdir -p "$OUT/conformance"
  for m in $MODS; do cp "$JAVA_DIR/$m/target/surefire-reports"/TEST-*.xml "$OUT/conformance/" 2>/dev/null; done
fi
if has search; then
  say "item 2: search by test"
  MODS="suci-persistence suci-app"
  for m in $MODS; do rm -rf "$JAVA_DIR/$m/target/surefire-reports"; done
  SUCI_TEST_EMBED_MODEL=1 mvn_test suci-persistence,suci-app 'SearchGateServerTest,SearchRoutesLeakageTest,LeakageV6SearchTest,SearchLimitsTest,AsOfReplayTest' || true
  rm -rf "$OUT/search" && mkdir -p "$OUT/search"
  for m in $MODS; do cp "$JAVA_DIR/$m/target/surefire-reports"/TEST-*.xml "$OUT/search/" 2>/dev/null; done
fi
if has tests && [ "$RUN_TESTS" = 1 ]; then
  say "item 7: full Maven verify and the three pytest suites"
  mkdir -p "$TMP"
  (cd "$JAVA_DIR" && TMPDIR="$TMP" HEAVY_TIMEOUT="${HEAVY_TIMEOUT:-2h}" "${HEAVY[@]}" nice -n 10 ./mvnw -q -o -Dmaven.repo.local="$M2" \
    -Djava.io.tmpdir="$TMP" verify); echo $? > "$OUT/builds/maven-verify.exit"
  rm -rf "$TMP"
  BUILD[maven-verify]="$OUT/builds/maven-verify.exit"
  for pair in "console-pytest:suci-ui:${SUCI_UI_PYTHON:-python3}" "ml-pytest:suci-ml:${SUCI_ML_PYTHON:-python3}" \
      "testdata-pytest:suci-testdata:${SUCI_TESTDATA_PYTHON:-python3}"; do
    IFS=: read -r key dir py <<< "$pair"
    if [ -z "$PLATFORM" ] || [ ! -d "$PLATFORM/$dir" ]; then echo 2 > "$OUT/builds/$key.exit"; BUILD[$key]="$OUT/builds/$key.exit"; continue; fi
    (cd "$PLATFORM/$dir" && "$py" -m pytest -q --junitxml "$OUT/builds/$key.xml"); echo $? > "$OUT/builds/$key.exit"
    BUILD[$key]="$OUT/builds/$key.exit"
  done
fi
if has report; then
  say "the report"
  rm -f "$OUT/cleanup/volumes.txt"
  if command -v docker >/dev/null 2>&1; then docker volume ls -q > "$OUT/cleanup/volumes.txt" 2>/dev/null || rm -f "$OUT/cleanup/volumes.txt"; fi
  ARGS="$OUT/r2-gate.args"
  {
    printf '%s\n' --out "$OUT" --repo "$REPO" --leakage-dir "$LEAK" --parts "$OUT/parts" --conformance "$OUT/conformance"
    printf '%s\n' --min-feed-positions "$MIN_FEED" --commit "$(git -C "$REPO" rev-parse HEAD 2>/dev/null || echo unknown)"
    printf '%s\n' --search-tests "$OUT/search"
    [ -n "$EVIDENCE" ] && printf '%s\n' --exam-evidence "$EVIDENCE"
    [ -n "$KEY_FILE" ] && printf '%s\n' --key-file "$KEY_FILE"
    for k in "${!BUILD[@]}"; do [ -n "${BUILD[$k]}" ] && printf '%s\n' "--$k" "${BUILD[$k]}"; done
    printf '%s\n' --db-urls "$SUCI_TEST_DB_URL,$SUCI_TEST_RELAY_DB_URL" --db-user "$SUCI_TEST_DB_USER" --db-password "$SUCI_TEST_DB_PASSWORD"
    [ -n "${SUCI_TEST_S3_ENDPOINT:-}" ] && printf '%s\n' --s3-endpoint "$SUCI_TEST_S3_ENDPOINT" --s3-key "${SUCI_TEST_S3_ACCESS_KEY:-}" --s3-secret "${SUCI_TEST_S3_SECRET_KEY:-}"
    [ -f "$OUT/cleanup/volumes.txt" ] && printf '%s\n' --volumes "$OUT/cleanup/volumes.txt"
  } > "$ARGS"
  rm -f "$ARGS.exit"
  mvn_test suci-eval 'R2GateRun' "-Dsuci.r2.gate.args-file=$ARGS" || true
  rm -f "$ARGS"                                    # it holds the test database password
  [ -f "$OUT/report.md" ] && cat "$OUT/report.md"
  CODE="$(cat "$ARGS.exit" 2>/dev/null || echo 2)"; rm -f "$ARGS.exit"
  case "$CODE" in
    0) echo "r2-gate: PASSED: $OUT/report.md" ;;
    1) echo "r2-gate: FAILED: $OUT/report.md" >&2 ;;
    *) echo "r2-gate: the report could not be written (see the test output in java/suci-eval/target/surefire-reports)." >&2; CODE=2 ;;
  esac
  exit "$CODE"
fi
exit 0
