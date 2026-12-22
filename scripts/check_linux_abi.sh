#!/usr/bin/env bash
# Fails when a library needs X11 or a newer glibc/libstdc++ than Ubuntu 22.04 and Debian 12 provide.
set -euo pipefail

MAX_GLIBC=2.35
MAX_GLIBCXX=3.4.30
LIB="$1"

if objdump -p "$LIB" | grep -E 'NEEDED +(libX11|libGLX|libGL\.|libxcb)'; then
    echo "$LIB links X11/GLX" >&2
    exit 1
fi

check() {
    local prefix="$1" max="$2" newest
    newest="$(objdump -T "$LIB" | grep -oE "\b${prefix}_[0-9.]+" | sort -uV | tail -n 1)"
    echo "$LIB: newest symbol version $newest (allowed: ${prefix}_$max)"
    if [[ "$(printf '%s\n' "$newest" "${prefix}_$max" | sort -V | tail -n 1)" != "${prefix}_$max" ]]; then
        objdump -T "$LIB" | grep -F "$newest" >&2
        exit 1
    fi
}
check GLIBC "$MAX_GLIBC"
check GLIBCXX "$MAX_GLIBCXX"
