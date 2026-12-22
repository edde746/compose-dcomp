#!/usr/bin/env bash
# Builds and tests libdcomp_host.so and libdcomp_testkit.so into native/build/<x64|arm64>/.
set -euo pipefail

CONFIG="${1:-Release}"
REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
case "$(uname -m)" in
    x86_64) ARCH=x64 ;;
    aarch64) ARCH=arm64 ;;
    *) echo "Unsupported architecture: $(uname -m)" >&2; exit 1 ;;
esac
BUILD_DIR="$REPO_ROOT/native/build/$ARCH"

cmake -S "$REPO_ROOT/native" -B "$BUILD_DIR" -G Ninja -DCMAKE_BUILD_TYPE="$CONFIG" \
    -DDCOMP_REQUIRE_XDG_TOPLEVEL_ICON=ON
cmake --build "$BUILD_DIR"
ctest --test-dir "$BUILD_DIR" --output-on-failure
ls -lh "$BUILD_DIR"/*.so
