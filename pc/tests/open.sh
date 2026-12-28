#!/usr/bin/env bash
# Opens the AppImage on a screen that nobody sees, takes pictures of the window and turns Hop off and on: open.sh FILE.AppImage PICTURE.png
# Needs Xvfb, dbus-run-session, xdotool, ImageMagick and Python.
set -euo pipefail
app="$(realpath "$1")" picture="$(realpath -m "$2")"
HOME="$(mktemp -d)"
export HOME DISPLAY=:77 WAYLAND_DISPLAY='' LIBGL_ALWAYS_SOFTWARE=1 APPIMAGE_EXTRACT_AND_RUN=1
Xvfb :77 -screen 0 1000x900x24 > /dev/null 2>&1 &
screen=$!
trap 'kill $screen' EXIT
sleep 1
APP="$app" PICTURE="$picture" CLOSE="$(realpath "$(dirname "$0")")/close.py" dbus-run-session -- bash -ec '
    chmod +x "$APP"
    "$APP" > "$HOME/said.txt" 2>&1 &
    app=$!
    for _ in $(seq 40); do window="$(xdotool search --name "^Hop$" 2>/dev/null | tail -1)" && [ -n "$window" ] && break; sleep 1; done
    sleep 6
    kill -0 $app || { cat "$HOME/said.txt"; exit 1; }
    import -window root "$PICTURE"
    options="$HOME/.local/share/io.github.aidem12.hop/hop/options.json"
    # Whether somebody has the port: B8D9 is 47321, and 0A is listening.
    taken() { grep -q ":B8D9 00000000:0000 0A" /proc/net/tcp; }
    press() { xdotool mousemove --window "$window" "$1" "$2" click 1; sleep 2; }
    must() { "$@" || { echo "failed: $*"; cat "$HOME/said.txt"; exit 1; }; }
    free() { ! taken; }
    quits() { for _ in $(seq 20); do kill -0 $app 2>/dev/null || return 0; sleep .5; done; return 1; }
    must taken
    press 354 35
    import -window root "${PICTURE%.png}-devices.png"
    press 386 403
    import -window root "${PICTURE%.png}-off.png"
    must free
    must grep -q "\"on\":false" "$options"
    # The button to turn it on is somewhere under the text.
    for y in $(seq 120 20 320); do taken || press 220 $y; done
    must taken
    must grep -q "\"on\":true" "$options"
    echo "Turned off and on"
    # Opening it again only shows the window of the first one.
    timeout 20 "$APP"
    # Turned off, closing the window quits instead of leaving Hop in the tray.
    press 354 35
    press 386 403
    must free
    python3 "$CLOSE" "$window"
    must quits
    echo "Closed when it was off"
'
folder="$HOME/.local/share/io.github.aidem12.hop/hop"
[ "$(stat -c %a "$folder")" = 700 ] && [ -s "$folder/device.key" ]
echo "It opened, on $(. /etc/os-release && echo "$PRETTY_NAME")"
