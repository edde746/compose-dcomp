#!/usr/bin/env bash
# Runs a command inside a private headless sway session with software GLES, for machines without a display.
set -euo pipefail

[[ $# -gt 0 ]] || { echo "usage: $0 <command> [args...]" >&2; exit 2; }

DIR="$(mktemp -d)"
trap 'rm -rf "$DIR"' EXIT
mkdir -m 700 "$DIR/runtime"
printf '%q ' "$@" > "$DIR/command"

cat > "$DIR/session" <<EOF
#!/usr/bin/env bash
set +e
bash "$DIR/command"
echo \$? > "$DIR/exit"
swaymsg exit
EOF
chmod +x "$DIR/session"

cat > "$DIR/config" <<EOF
xwayland disable
output HEADLESS-1 resolution 1920x1080@60Hz
seat * hide_cursor 0
exec $DIR/session
EOF


# Without a UTF-8 locale Java replaces every non-ASCII character in the arguments of the tools it starts.
env -u DISPLAY -u WAYLAND_DISPLAY -u SWAYSOCK LC_ALL=C.UTF-8 \
    XDG_RUNTIME_DIR="$DIR/runtime" \
    WLR_BACKENDS=headless WLR_LIBINPUT_NO_DEVICES=1 WLR_RENDERER_ALLOW_SOFTWARE=1 LIBGL_ALWAYS_SOFTWARE=1 \
    dbus-run-session -- sway -c "$DIR/config" || true

[[ -f "$DIR/exit" ]] || { echo "sway ended before the command finished" >&2; exit 1; }
exit "$(cat "$DIR/exit")"
