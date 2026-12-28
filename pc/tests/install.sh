#!/usr/bin/env bash
# Installs Hop with its installer on a screen that nobody sees, over an open one too, and takes it out: install.sh APP.AppImage INSTALLER.AppImage PICTURE.png
# Needs the same as open.sh.
set -euo pipefail
app="$(realpath "$1")" installer="$(realpath "$2")" picture="$(realpath -m "$3")"
HOME="$(mktemp -d)"
export HOME DISPLAY=:78 WAYLAND_DISPLAY='' LIBGL_ALWAYS_SOFTWARE=1 APPIMAGE_EXTRACT_AND_RUN="${APPIMAGE_EXTRACT_AND_RUN-1}"
# Set to nothing, the AppImages are mounted, as on a real system.
[ -n "$APPIMAGE_EXTRACT_AND_RUN" ] || unset APPIMAGE_EXTRACT_AND_RUN
unset XDG_DATA_HOME
Xvfb :78 -screen 0 1000x900x24 > /dev/null 2>&1 &
screen=$!
trap 'kill $screen; pkill -f "$HOME" || true' EXIT
sleep 1
chmod +x "$app" "$installer"
APP="$app" INSTALLER="$installer" PICTURE="$picture" timeout 300 dbus-run-session -- bash -ec '
    there="$HOME/.local/opt/hop" entry="$HOME/.local/share/applications/hop-app.desktop" auto="$HOME/.config/autostart/Hop.desktop"
    must() { "$@" || { echo "failed: $*"; cat "$HOME"/said*.txt; import -window root "${PICTURE%.png}-failed.png"; exit 1; }; }
    waits() { for _ in $(seq 60); do "$@" && return 0; sleep .5; done; return 1; }
    # Whether Hop has its port: B8D9 is 47321, and 0A is listening.
    taken() { grep -q ":B8D9 00000000:0000 0A" /proc/net/tcp; }
    owner() { dbus-send --session --print-reply --dest=org.freedesktop.DBus / org.freedesktop.DBus.GetConnectionUnixProcessID string:io.github.aidem12.hop.SingleInstance 2>/dev/null | awk "/uint32/ { print \$2 }"; }
    started() { owner > /dev/null && [ -n "$(owner)" ] && [ "$(owner)" != "${before:-}" ] && taken; }
    from() { tr "\0" "\n" < "/proc/$(owner)/environ" | grep -qxF "APPIMAGE=$1"; }
    ended() { ! kill -0 "$1" 2>/dev/null; }
    # Waits for a window that is not the one of the open Hop, and until it has drawn itself.
    find() { window="$(xdotool search --onlyvisible --name "^Hop$" 2>/dev/null | grep -vxF "${old:-none}" | tail -1)"; [ -n "$window" ]; }
    look() { must waits find; sleep 5; must find; xdotool windowraise "$window"; }
    # The main button is somewhere in the window: presses down to it until it has done its work.
    press() { for y in $(seq 170 15 "$1"); do "${@:2}" && break; xdotool mousemove --window "$window" 220 "$y" click 1; sleep .4; done; }
    copied() { [ -e "$there/version" ]; }

    # Hop is open from an AppImage somewhere else, and starts with the session from there.
    "$APP" > "$HOME/said1.txt" 2>&1 & first=$!
    must waits started
    must from "$APP"
    look; old="$window"
    mkdir -p "$(dirname "$auto")"; printf "[Desktop Entry]\nName=Hop\nExec=%s --hidden\n" "$APP" > "$auto"

    before="$(owner)"
    "$INSTALLER" > "$HOME/said2.txt" 2>&1 & second=$!
    look
    import -window root "$PICTURE"
    must taken
    press 380 copied
    must waits copied
    must waits started
    must waits ended "$first"
    must waits ended "$second"
    must from "$there/Hop.AppImage"
    must cmp "$INSTALLER" "$there/Hop.AppImage"
    must grep -qxF "Exec=\"$there/Hop.AppImage\" --hidden" "$auto"
    echo "Installed over the one that was open"

    # What the menu does: only shows the window of the one that is open.
    command="$(sed -n "s/^Exec=//p" "$entry" | head -1)"
    eval "timeout 30 $command"
    must started
    folder="$HOME/.local/share/io.github.aidem12.hop/hop"
    must [ -s "$folder/device.key" ]
    key="$(sha256sum < "$folder/device.key")"

    # The installer again: now it has a way to take Hop out too.
    old=""; look; old="$window"
    "$INSTALLER" > "$HOME/said3.txt" 2>&1 & third=$!
    look
    import -window root "${PICTURE%.png}-again.png"
    kill $third; wait $third || true

    gone() { [ ! -e "$there" ]; }
    command="$(sed -n "s/^Exec=//p" "$entry" | tail -1)"
    eval "$command" > "$HOME/said4.txt" 2>&1 & fourth=$!
    look
    import -window root "${PICTURE%.png}-remove.png"
    press 380 gone
    must waits gone
    must waits ended "$fourth"
    must [ ! -e "$entry" ]
    must [ ! -e "$auto" ]
    must [ -z "$(command find "$HOME/.local/share/icons" -type f)" ]
    must [ -z "$(owner)" ]
    must [ "$key" = "$(sha256sum < "$folder/device.key")" ]
    echo "Taken out, with what it knew still there"
'
echo "Installed and taken out, on $(. /etc/os-release && echo "$PRETTY_NAME")"
