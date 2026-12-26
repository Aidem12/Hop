#!/usr/bin/env bash
# Copies the project (WSL, the source of truth) to its one build folder on Windows. Runs inside Ubuntu:
#   timeout 120 bash ~/Proyectos/Hop/pc/tools/sync.sh /mnt/c/.../scratchpad/hop-pc-build
set -euo pipefail
source="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)"
target="$(realpath -m "${1:?Give the build folder: .../hop-pc-build}")"
# rsync --delete empties what is not in the project, so anything but a folder called hop-pc-build is refused.
[[ "$(basename "$target")" == hop-pc-build ]] || { echo "Refused: $target is not called hop-pc-build." >&2; exit 2; }
if [[ -d "$target" && -n "$(ls -A "$target")" ]] && [[ ! -f "$target/src-tauri/tauri.conf.json" ]]; then
    echo "Refused: $target has something else in it." >&2; exit 2
fi
mkdir -p "$target"
rsync -rt --delete --exclude=node_modules --exclude=dist --exclude=/src-tauri/target --exclude=/src-tauri/gen \
    --exclude=/src-tauri/Cargo.lock --exclude=/package-lock.json "$source/" "$target/"
# The lists of exact versions are made on Windows; here only when there is none.
for lock in src-tauri/Cargo.lock package-lock.json; do
    [[ -f "$source/$lock" && ! -f "$target/$lock" ]] && cp "$source/$lock" "$target/$lock"
done
echo "Copied to $target"
