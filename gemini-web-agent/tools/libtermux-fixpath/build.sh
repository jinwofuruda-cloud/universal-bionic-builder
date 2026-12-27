#!/data/data/com.termux/files/usr/bin/bash
# Rebuild libtermux-fixpath.so (arm64 Android, Bionic).
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
clang -shared -fPIC -O2 -o "$HERE/libtermux-fixpath.so" "$HERE/prefix_redirect.c" -ldl
echo "built: $HERE/libtermux-fixpath.so"
