#!/usr/bin/env bash
# Installs the Ubuntu packages needed to run compose-dcomp windows headlessly (runtime) and to compile the native
# library as well (build).
set -euo pipefail

PACKAGES=(sway grim wtype wl-clipboard dbus libegl1 libgles2 libgl1 libegl-mesa0 libgl1-mesa-dri
    libwayland-egl1 libwayland-cursor0 libxkbcommon0 xkb-data libdbus-1-3 libfontconfig1 fonts-dejavu-core)
case "${1:-build}" in
    runtime) ;;
    build) PACKAGES+=(cmake ninja-build pkg-config g++-12 libwayland-dev wayland-protocols libxkbcommon-dev
        libegl-dev libgles-dev libdbus-1-dev) ;;
    *) echo "usage: $0 [runtime|build]" >&2; exit 2 ;;
esac

sudo apt-get update
sudo apt-get install -y --no-install-recommends "${PACKAGES[@]}"
