#!/usr/bin/env bash
# Makes the installer from the AppImage of the app: the same, with the file that tells Hop to install itself (install.rs).
#   pc/tools/installer.sh Hop_X.Y.Z_amd64.AppImage Hop_X.Y.Z_Installer.AppImage
# Needs mksquashfs (squashfs-tools).
set -euo pipefail
app="$(realpath "$1")" installer="$(realpath -m "$2")"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
cd "$work"
"$app" --appimage-extract > /dev/null
touch squashfs-root/installer
mksquashfs squashfs-root files -root-owned -noappend -no-xattrs -comp zstd -quiet -no-progress
head -c "$("$app" --appimage-offset)" "$app" | cat - files > "$installer"
chmod 755 "$installer"
