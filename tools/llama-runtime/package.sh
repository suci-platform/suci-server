#!/bin/sh
# Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
# package.sh: makes one runtime folder of suci-models (S13, Bundled_LLM.md §3) from a llama.cpp build: llama-runtime.zip (flat: the executable
# and the libraries it loads, symbolic links resolved), runtime.json (each file inside with its size and SHA-256: the server checks every one
# after unpacking), LICENSE, THIRD-PARTY.txt and PROVENANCE.txt. pieces.json is then written by bin/suci-model-cut, which pins all of them.
# On Windows use package.cmd. Nothing is downloaded.
#   tools/llama-runtime/package.sh <llama.cpp source> <build/bin> <platform> <suci-models/runtime/llama-server-v1.2.0/<platform>> "<cmake line>" [not-portable reason]
set -eu
[ $# -ge 5 ] || { echo "usage: package.sh <llama.cpp source> <build/bin> <platform> <out folder> \"<cmake line>\" [not-portable reason]" >&2; exit 2; }
src=$(cd "$1" && pwd); bin=$(cd "$2" && pwd); platform=$3; out=$4; cmake_line=$5; not_portable=${6:-}
here=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
case "$platform" in
  linux-x64|linux-aarch64) exe=llama-server ;;
  win-x64) exe=llama-server.exe ;;
  *) echo "package.sh: the platform is linux-x64, linux-aarch64 or win-x64" >&2; exit 2 ;;
esac
commit=$(git -C "$src" rev-parse HEAD)
version=$(git -C "$src" describe --tags --exact-match 2>/dev/null | grep '^v' || echo "$commit")
mkdir -p "$out"
stage="$out/.stage"; rm -rf "$stage"; mkdir -p "$stage"
cp -L "$bin/$exe" "$stage/"
# every shared library beside the executable that a llama-server build makes; dynamic CPU variants included (GGML_BACKEND_DL)
for f in "$bin"/*.so.1 "$bin"/libllama-server-impl.so "$bin"/libggml-cpu-*.so "$bin"/*.dll; do
  [ -e "$f" ] || continue
  case "$(basename "$f")" in libllama-bench-impl*|libllama-cli-impl*|libllama-quantize-impl*) continue ;; esac
  cp -L "$f" "$stage/"
done
( cd "$stage" && rm -f ../llama-runtime.zip && zip -q -X -D ../llama-runtime.zip * )
{
  printf '{\n  "runtime" : "llama-server",\n  "version" : "%s",\n  "commit" : "%s",\n  "platform" : "%s",\n  "executable" : "%s",\n' \
    "$version" "$commit" "$platform" "$exe"
  if [ -n "$not_portable" ]; then printf '  "portable" : false,\n  "note" : "%s",\n' "$not_portable"; else printf '  "portable" : true,\n'; fi
  printf '  "files" : {\n'
  first=1
  for f in $(cd "$stage" && ls | LC_ALL=C sort); do
    [ $first -eq 1 ] || printf ',\n'; first=0
    printf '    "%s" : { "size" : %s, "sha256" : "%s" }' "$f" "$(wc -c < "$stage/$f" | tr -d ' ')" "$(sha256sum "$stage/$f" | cut -d' ' -f1)"
  done
  printf '\n  }\n}\n'
} > "$out/runtime.json"
cp "$src/LICENSE" "$out/LICENSE"
"$here/third-party.sh" "$src" > "$out/THIRD-PARTY.txt"
{
  echo "runtime: llama.cpp llama-server $version (commit $commit), $platform"
  echo "source: https://github.com/ggml-org/llama.cpp at commit $commit (licence MIT, LICENSE here; bundled third-party licences in THIRD-PARTY.txt)"
  echo "packaged: $(date -u +%Y-%m-%d) on $(uname -sm), compiler: $( (cc --version 2>/dev/null || echo unknown) | head -1)"
  echo "cmake: $cmake_line"
  [ -z "$not_portable" ] || echo "NOT PORTABLE: $not_portable"
  echo "llama-runtime.zip sha256: $(sha256sum "$out/llama-runtime.zip" | cut -d' ' -f1)"
  echo "files: as runtime.json (each file's size and SHA-256 after unpacking)"
} > "$out/PROVENANCE.txt"
rm -rf "$stage"
echo "package.sh: wrote $out; now write its pieces.json:"
echo "  bin/suci-model-cut $out $out --file llama-runtime.zip --sha256 $(sha256sum "$out/llama-runtime.zip" | cut -d' ' -f1) --model llama-server-$version-$platform --revision $commit --source https://github.com/ggml-org/llama.cpp --licence MIT"
