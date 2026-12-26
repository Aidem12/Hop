#!/usr/bin/env bash
# Copies the project (WSL, the source of truth) to its one build folder on Windows. Runs inside Ubuntu:
#   timeout 120 bash ~/Proyectos/Hop/android/tools/sync.sh /mnt/c/.../scratchpad/hop-build
set -euo pipefail
source="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)"
target="$(realpath -m "${1:?Give the build folder: .../hop-build}")"
# rsync --delete empties what is not in the project, so anything but a folder called hop-build is refused.
[[ "$(basename "$target")" == hop-build ]] || { echo "Refused: $target is not called hop-build." >&2; exit 2; }
[[ "$source" != "$target" && "$source" != "$target"/* ]] || { echo "Refused: this is the build folder. Run it from ~/Proyectos/Hop/android." >&2; exit 2; }
grep -q '"Hop"' "$source/settings.gradle.kts" || { echo "Refused: $source is not the Hop project." >&2; exit 2; }
if [[ -d "$target" && -n "$(ls -A "$target")" ]] && ! grep -qs '"Hop"' "$target/settings.gradle.kts"; then
    echo "Refused: $target has something else in it." >&2; exit 2
fi
command -v rsync >/dev/null || { echo "rsync is missing: sudo apt install rsync" >&2; exit 3; }
mkdir -p "$target"
rsync -rt --delete --exclude=/.git --exclude=build --exclude=.gradle --exclude=.kotlin \
    --exclude=/local.properties --exclude=/out "$source/" "$target/"
echo "Copied to $target"
