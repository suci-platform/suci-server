#!/bin/sh
# Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
# build-linux.sh <llama.cpp at the pinned commit> <linux-x64|linux-aarch64> <image@sha256:digest> <suci-models>: builds llama-server in the
# manylinux_2_28 image (Dockerfile.linux) with no network, refuses a binary that needs a glibc newer than 2.28, and packages the runtime folder.
set -eu
[ $# -eq 4 ] || { echo "usage: build-linux.sh <llama.cpp> <linux-x64|linux-aarch64> <image@sha256:digest> <suci-models>" >&2; exit 2; }
src=$(cd "$1" && pwd); platform=$2; image=$3; models=$(cd "$4" && pwd)
here=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
[ "$(git -C "$src" rev-parse HEAD)" = 7b923e60af99239b876f33c192b736623ab573cf ] || { echo "build-linux.sh: llama.cpp is not at the pinned commit" >&2; exit 1; }
out="$here/out/$platform"; rm -rf "$out"
docker build --network=none -f "$here/Dockerfile.linux" --build-arg BASE="$image" -o "$out" "$src"
floor=$(cat "$out/glibc-floor.txt"); rm -f "$out/glibc-floor.txt"
case "$floor" in GLIBC_2.[0-9]|GLIBC_2.1[0-9]|GLIBC_2.2[0-8]) ;; *) echo "build-linux.sh: the binaries need $floor, newer than glibc 2.28" >&2; exit 1 ;; esac
"$here/package.sh" "$src" "$out" "$platform" "$models/runtime/llama-server-v1.2.0/$platform" \
  "$(sed -n 's/^RUN cmake /cmake /p' "$here/Dockerfile.linux") (in $image; glibc floor $floor)"
