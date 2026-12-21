#!/usr/bin/env bash
set -euo pipefail

CONFIG="${1:-Release}"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
NATIVE_DIR="$REPO_ROOT/native"
BUILD_DIR="$NATIVE_DIR/build"

# Window icons need xdg-toplevel-icon-v1 (wayland-protocols >= 1.37): this build, CI's and the harness's, requires it.
cmake -S "$NATIVE_DIR" -B "$BUILD_DIR" -G Ninja -DCMAKE_BUILD_TYPE="$CONFIG" -DDCOMP_REQUIRE_XDG_TOPLEVEL_ICON=ON
cmake --build "$BUILD_DIR" --config "$CONFIG"
ctest --test-dir "$BUILD_DIR" --output-on-failure
ls -lh "$BUILD_DIR/libdcomp_host.so"
