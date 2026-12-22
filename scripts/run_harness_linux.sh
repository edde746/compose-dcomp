#!/usr/bin/env bash
# Runs harness suites (default: all) against freshly built native libraries in the current Wayland session.
set -euo pipefail

[[ $# -gt 0 ]] || set -- all
cd "$(dirname "${BASH_SOURCE[0]}")/.."

if [[ -z "${WAYLAND_DISPLAY:-}" ]]; then
    echo "WAYLAND_DISPLAY is not set. Run inside a Wayland session or through scripts/with_headless_sway.sh." >&2
    exit 1
fi

./scripts/build_native_linux.sh
./gradlew :harness:writeClasspath

case "$(uname -m)" in x86_64) ARCH=x64 ;; *) ARCH=arm64 ;; esac
NATIVE_DIR="$PWD/native/build/$ARCH"

# Without DISPLAY nothing can fall back to XWayland.
exec env -u DISPLAY "${JAVA_HOME:+$JAVA_HOME/bin/}java" \
    --enable-native-access=ALL-UNNAMED \
    "-Dcompose.dcomp.native.path=$NATIVE_DIR/libdcomp_host.so" \
    "-Dcompose.dcomp.testkit.path=$NATIVE_DIR/libdcomp_testkit.so" \
    -cp "$(cat harness/build/harness.classpath)" \
    dev.composedcomp.harness.HarnessMainKt "$@"
