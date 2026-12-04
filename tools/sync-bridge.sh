#!/usr/bin/env bash
# Copies the Lilyco bridge scripts from a lilyco-game checkout into the APK
# assets, so the APK ships exactly the bridge the desktop player uses.
#
#   tools/sync-bridge.sh [path/to/lilyco-game]
#
# Defaults to ../../lilyco-game-portable next to this repository.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SRC="${1:-$ROOT/../../lilyco-game-portable/engine}"

if [[ ! -d "$SRC" ]]; then
    echo "No bridge sources at $SRC" >&2
    echo "Usage: $0 [path/to/lilyco-game/engine]" >&2
    exit 1
fi

DEST="$ROOT/app/src/main/assets/bridge"
mkdir -p "$DEST"

# lease.rb must load first (it takes the session lock), bootstrap.rb last (it
# hooks Input.update after every wrap script is in place). Everything else is
# loaded by bootstrap.rb from __dir__.
FILES=(lease.rb bootstrap.rb compat.rb bridge.rb semantic.rb scene_controls.rb trainer.rb live.rb)

for name in "${FILES[@]}"; do
    if [[ ! -f "$SRC/$name" ]]; then
        echo "missing $SRC/$name" >&2
        exit 1
    fi
    cp "$SRC/$name" "$DEST/$name"
done

# A stale script from an older checkout would still be extracted by the
# launcher and loaded by bootstrap.rb, so drop anything not in FILES.
for existing in "$DEST"/*.rb; do
    [[ -e "$existing" ]] || continue
    base="$(basename "$existing")"
    keep=0
    for name in "${FILES[@]}"; do
        [[ "$base" == "$name" ]] && keep=1
    done
    if [[ $keep -eq 0 ]]; then
        echo "removing stale $base"
        rm -f "$existing"
    fi
done

echo "Synced ${#FILES[@]} bridge scripts from $SRC"
ls -l "$DEST"
