#!/usr/bin/env bash
# Opens the AppImage on a screen that nobody sees and takes a picture of the window: open.sh FILE.AppImage PICTURE.png
# Needs Xvfb, dbus-run-session, xdotool and ImageMagick.
set -euo pipefail
app="$(realpath "$1")" picture="$(realpath -m "$2")"
HOME="$(mktemp -d)"
export HOME DISPLAY=:77 WAYLAND_DISPLAY='' LIBGL_ALWAYS_SOFTWARE=1 APPIMAGE_EXTRACT_AND_RUN=1
Xvfb :77 -screen 0 1000x900x24 > /dev/null 2>&1 &
screen=$!
trap 'kill $screen' EXIT
sleep 1
APP="$app" PICTURE="$picture" dbus-run-session -- bash -ec '
    chmod +x "$APP"
    "$APP" > "$HOME/said.txt" 2>&1 &
    app=$!
    for _ in $(seq 40); do window="$(xdotool search --name "^Hop$" 2>/dev/null | tail -1)" && [ -n "$window" ] && break; sleep 1; done
    sleep 6
    kill -0 $app || { cat "$HOME/said.txt"; exit 1; }
    import -window root "$PICTURE"
    # Opening it again only shows the window of the first one.
    timeout 20 "$APP"
    kill $app
'
folder="$HOME/.local/share/io.github.aidem12.hop/hop"
[ "$(stat -c %a "$folder")" = 700 ] && [ -s "$folder/device.key" ]
echo "It opened, on $(. /etc/os-release && echo "$PRETTY_NAME")"
