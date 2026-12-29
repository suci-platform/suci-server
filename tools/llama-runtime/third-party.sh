#!/bin/sh
# Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
# third-party.sh <llama.cpp source>: the licences of the code compiled into llama-server at the pinned commit, for THIRD-PARTY.txt and NOTICE.
set -eu
src=$1
sep() { printf '\n------------------------------------------------------------------------------------------------------------------------------------\n%s\n\n' "$1"; }
echo "Third-party licences of llama.cpp's llama-server as Sūci ships it (commit $(git -C "$src" rev-parse HEAD))."
echo "Linked from the system at run time and not shipped: the C and C++ runtimes of the build image (glibc; libstdc++ and libgcc where not linked statically)."
sep "llama.cpp and ggml (MIT)"; cat "$src/LICENSE"
sep "nlohmann/json (MIT), vendor/nlohmann"; cat "$src/licenses/LICENSE-jsonhpp"
sep "cpp-httplib (MIT), vendor/cpp-httplib"; cat "$src/vendor/cpp-httplib/LICENSE"
sep "Wuffs (Apache-2.0 or MIT), vendor/wuffs"; cat "$src/vendor/wuffs/LICENSE"
for d in "$src"/vendor/hash/*/; do
  for l in "$d"LICENSE*; do [ -f "$l" ] && { sep "$(basename "$d") (vendor/hash/$(basename "$d"))"; cat "$l"; }; done
done
sep "miniaudio (public domain or MIT No Attribution), vendor/miniaudio: licence text from the header"
sed -n '/^This software is available as a choice of the following licenses/,/^\*\//p' "$src/vendor/miniaudio/miniaudio.h" | head -80
sep "subprocess.h (The Unlicense), vendor/sheredom: licence text from the header"
sed -n '1,32p' "$src/vendor/sheredom/subprocess.h"
