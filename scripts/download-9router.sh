#!/usr/bin/env bash
set -euo pipefail

# Bundles the 9Router CLI so a fresh DarrenCode install already has the local
# gateway Claude Code points at. 9Router is MIT; its runtime dependencies are
# installed on device by its own launcher, and this script deliberately skips
# postinstall here so nothing native is pulled into the build host.
#
# Output: android/app/src/main/assets/usr/share/9router/, which the ordinary
# `usr` extraction on first run copies to filesDir/usr/share/9router.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(dirname "$SCRIPT_DIR")"

VERSION="0.5.123"
DEST="$ROOT_DIR/android/app/src/main/assets/usr/share/9router"
WORK="$ROOT_DIR/toolchains/9router-$VERSION"

have_current() {
    [ -f "$DEST/cli.js" ] || return 1
    [ -f "$DEST/package.json" ] || return 1
    python3 - "$DEST/package.json" "$VERSION" <<'PY'
import json, sys
try:
    version = json.load(open(sys.argv[1]))["version"]
except Exception:
    raise SystemExit(1)
raise SystemExit(0 if version == sys.argv[2] else 1)
PY
}

if have_current; then
    echo "9router $VERSION already unpacked at ${DEST#$ROOT_DIR/}"
    exit 0
fi

rm -rf "$WORK"
mkdir -p "$WORK"
echo "Installing 9router@$VERSION"
( cd "$WORK" && npm install --ignore-scripts --omit=dev --no-audit --no-fund \
    "9router@$VERSION" >/dev/null )

[ -f "$WORK/node_modules/9router/cli.js" ] || {
    echo "9router install produced no cli.js" >&2
    exit 1
}

rm -rf "$DEST"
mkdir -p "$DEST"
cp -a "$WORK/node_modules/9router/." "$DEST/"
cp -a "$WORK/node_modules" "$DEST/node_modules"
rm -rf "$DEST/node_modules/9router"

# Gradle refuses to package a symlink ("Couldn't follow symbolic link"), and
# npm's only symlinks here are the .bin shims nothing at runtime invokes.
# Remove every link so the asset tree is plain files.
rm -rf "$DEST/node_modules/.bin"
find "$DEST" -type l -delete
if [ -n "$(find "$DEST" -type l -print -quit)" ]; then
    echo "9router bundle still contains a symlink" >&2
    exit 1
fi

for required in cli.js package.json node_modules/enquirer; do
    [ -e "$DEST/$required" ] || {
        echo "9router bundle is missing $required" >&2
        exit 1
    }
done

echo "Unpacked 9router $VERSION to ${DEST#$ROOT_DIR/} ($(du -sh "$DEST" | cut -f1))"
