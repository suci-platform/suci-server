#!/bin/sh
# Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
# librarian-exam: the Librarian's Library Exam (librarian-v1: 192 questions, EN, FR and DE). Two ways:
#   bin/librarian-exam.sh server <server url> <token file> <card uuid> <out folder>
#       the run a model card is approved on: the server asks its local model, signs the report and links it to the card
#   bin/librarian-exam.sh local <model.gguf> <name> <out folder> [port] [extra suci-eval options, such as --limit 5]
#       a trial on one GGUF model: starts llama.cpp's llama-server on it, runs bin/suci-eval exam run --local, stops the server it started;
#       the report is signed with a key of this machine and approves no card
#   LLAMA_SERVER (default ~/suci-bench-scratch/llama.cpp/build/bin/llama-server), LLAMA_THREADS (default 12)
set -eu
usage() { sed -n '3,9p' "$0" >&2; exit 2; }
here=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
[ $# -ge 1 ] || usage
mode=$1; shift
case $mode in
server)
  [ $# -eq 4 ] || usage
  exec "$here/suci-eval" exam run --server "$1" --token-file "$2" --exam librarian-v1 --card "$3" --out "$4" ;;
local)
  [ $# -ge 3 ] || usage ;;
*) usage ;;
esac
gguf=$1; name=$2; out=$3; port=${4:-18431}; [ $# -ge 4 ] && shift 4 || shift 3
server="${LLAMA_SERVER:-$HOME/suci-bench-scratch/llama.cpp/build/bin/llama-server}"
[ -f "$gguf" ] || { echo "librarian-exam: no model file $gguf" >&2; exit 2; }
[ -x "$server" ] || { echo "librarian-exam: no llama-server at $server (set LLAMA_SERVER)" >&2; exit 2; }
sha=$(sha256sum "$gguf" | cut -d' ' -f1)
mkdir -p "$out"
"$server" -m "$gguf" --host 127.0.0.1 --port "$port" -c 8192 -t "${LLAMA_THREADS:-12}" -np 1 --temp 0 >"$out/llama-server.log" 2>&1 &
pid=$!
trap 'kill $pid 2>/dev/null || true' EXIT INT TERM
i=0
until curl -sf "http://127.0.0.1:$port/health" >/dev/null 2>&1; do
  i=$((i + 1)); [ $i -lt 300 ] || { echo "librarian-exam: llama-server did not start; see $out/llama-server.log" >&2; exit 2; }
  kill -0 $pid 2>/dev/null || { echo "librarian-exam: llama-server stopped; see $out/llama-server.log" >&2; exit 2; }
  sleep 1
done
"$here/suci-eval" exam run --local --exam librarian-v1 --llm-url "http://127.0.0.1:$port/v1" --model "$name" --model-sha256 "$sha" \
  --out "$out" --key-file "$out/exam-signing.key" "$@"
