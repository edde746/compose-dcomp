#!/usr/bin/env bash
set -euo pipefail

SUITE="${1:-linux}"
REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$REPO_ROOT"

if [[ -z "${WAYLAND_DISPLAY:-}" ]]; then
    echo "ERROR: WAYLAND_DISPLAY is not set. Run inside a live Wayland session." >&2
    exit 1
fi

NATIVE_SO="$REPO_ROOT/native/build/libdcomp_host.so"
if [[ ! -f "$NATIVE_SO" ]]; then
    echo "Building libdcomp_host.so..."
    "$REPO_ROOT/scripts/build_native_linux.sh"
fi

GRADLE_CMD="${GRADLE_BIN:-./gradlew}"
if [[ ! -x "$GRADLE_CMD" && -n "$(command -v gradle || true)" ]]; then
    GRADLE_CMD="gradle"
fi

"$GRADLE_CMD" :shims:test :host:test :harness:writeClasspath --no-daemon

CP_FILE="$REPO_ROOT/harness/build/harness.classpath"
CP="$(cat "$CP_FILE")"
JAVA_BIN="${JAVA_HOME:+${JAVA_HOME}/bin/java}"
JAVA_BIN="${JAVA_BIN:-java}"

# Explicitly unset DISPLAY to guarantee pure Wayland execution with zero X11 / XWayland!
run_harness() {
    env -u DISPLAY "$JAVA_BIN" \
        --enable-native-access=ALL-UNNAMED \
        "-Dcompose.dcomp.native.path=$NATIVE_SO" \
        -cp "$CP" \
        dev.composedcomp.harness.HarnessMainKt \
        "$@"
}

if [[ "$SUITE" == "shelltheme" ]]; then
    # However the run ends, puts back the colour scheme a killed run left changed (from the suite's journal).
    trap 'run_harness shelltheme-restore' EXIT
    trap 'exit 143' TERM INT
fi

run_harness "$SUITE"
