#!/usr/bin/env bash
set -euo pipefail

# Overlay this maintainer's personal Claude config onto the bundled seed before a
# private build. The committed seed ships generic files only, so a build that
# skips this step is safe to hand to anyone; a build that runs it is for this
# phone alone and must not be published.
#
#   ./scripts/apply-personal-seed.sh [source-dir]
#
# source-dir defaults to the sibling personal-seed tree and is a home/.claude
# layout. Files are copied over the seed; nothing is deleted, so a personal file
# with no counterpart in the seed still lands. Set REVERT=1 to restore the
# committed seed instead.

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SEED_DIR="$ROOT_DIR/android/app/src/main/assets/seed/home/dot-claude"
SRC_DIR="${1:-$(cd "$ROOT_DIR/.." && pwd)/ops/dc/personal-seed/home/.claude}"

if [ "${REVERT:-0}" = "1" ]; then
    echo "=== Restoring the committed seed ==="
    git -C "$ROOT_DIR" checkout -- android/app/src/main/assets/seed
    echo "=== Committed seed restored ==="
    exit 0
fi

if [ ! -d "$SRC_DIR" ]; then
    echo "No personal seed at $SRC_DIR; nothing to overlay." >&2
    echo "Pass its path as the first argument, or set REVERT=1 to restore." >&2
    exit 1
fi

echo "=== Applying personal seed over the committed one ==="
find "$SRC_DIR" -type f | while read -r src; do
    rel="${src#"$SRC_DIR"/}"
    dest="$SEED_DIR/$rel"
    mkdir -p "$(dirname "$dest")"
    cp "$src" "$dest"
    echo "  $rel"
done
echo "=== Personal seed applied. This tree is NOT safe to publish. ==="
echo "    Run REVERT=1 $0 before committing or building a public APK."
