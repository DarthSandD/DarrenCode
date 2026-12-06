#!/usr/bin/env bash
set -euo pipefail

# Bundles the SuperHive CLI so a DarrenCode install can host a Hive Server and
# bring the agent CLIs it already runs into a shared room.
#
# Why a vendored copy rather than `npm install superhive` on device: the app has
# no npm registry access on first run, and the package pulls one native module
# (`better-sqlite3`) whose prebuilt binding is glibc-only. That module is
# replaced below by a stand-in over Node 24's built-in `node:sqlite`, which is
# what `assets/server.js` already uses for the bundled 9Router for the same
# reason. Nothing native is pulled into the build host.
#
# Output: android/app/src/main/assets/usr/share/superhive/, which the ordinary
# `usr` extraction on first run copies to filesDir/usr/share/superhive.
#
# Pinned to an exact version: SuperHive's Bridge protocol and its MCP tool
# surface change between minor releases, so an unpinned install would make the
# APK's behaviour depend on the day it was built.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(dirname "$SCRIPT_DIR")"

VERSION="0.8.0"
DEST="$ROOT_DIR/android/app/src/main/assets/usr/share/superhive"
WORK="$ROOT_DIR/toolchains/superhive-$VERSION"

# The one module SuperHive imports that cannot ship on Android. Kept beside this
# script so the substitution is reviewable rather than generated inline.
SHIM_DIR="$ROOT_DIR/scripts/superhive-sqlite-shim"

have_current() {
    [ -f "$DEST/dist/cli.js" ] || return 1
    [ -f "$DEST/package.json" ] || return 1
    [ -f "$DEST/web/index.html" ] || return 1
    [ -f "$DEST/node_modules/better-sqlite3/index.js" ] || return 1
    # A tree unpacked before the .gz sweep below existed still counts as current
    # by every other measure, and would keep failing :app:mergeDebugAssets.
    [ -z "$(find "$DEST" -type f -name '*.gz' -print -quit)" ] || return 1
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
    echo "superhive $VERSION already unpacked at ${DEST#$ROOT_DIR/}"
    exit 0
fi

rm -rf "$WORK"
mkdir -p "$WORK"
echo "Installing superhive@$VERSION"
# --ignore-scripts on purpose: better-sqlite3's install hook runs
# prebuild-install/node-gyp and would either download a glibc binding or try to
# compile on the build host. The shim below replaces the module outright.
( cd "$WORK" && npm install --ignore-scripts --omit=dev --no-audit --no-fund \
    "superhive@$VERSION" >/dev/null )

[ -f "$WORK/node_modules/superhive/dist/cli.js" ] || {
    echo "superhive install produced no dist/cli.js" >&2
    exit 1
}
[ -d "$WORK/node_modules/superhive/web" ] || {
    echo "superhive install produced no web/ UI bundle" >&2
    exit 1
}

rm -rf "$DEST"
mkdir -p "$DEST"
cp -a "$WORK/node_modules/superhive/." "$DEST/"
cp -a "$WORK/node_modules" "$DEST/node_modules"
rm -rf "$DEST/node_modules/superhive"

# Replace the native module with the node:sqlite-backed stand-in. The directory
# is removed first so no glibc .node binding can be picked up by a later step
# that scans for addons (build-glibc-shim.sh scans this tree).
rm -rf "$DEST/node_modules/better-sqlite3"
mkdir -p "$DEST/node_modules/better-sqlite3"
cp "$SHIM_DIR/index.js" "$DEST/node_modules/better-sqlite3/index.js"
cp "$SHIM_DIR/package.json" "$DEST/node_modules/better-sqlite3/package.json"

# Gradle refuses to package a symlink ("Couldn't follow symbolic link"), and
# npm's only symlinks here are the .bin shims nothing at runtime invokes.
# Remove every link so the asset tree is plain files.
rm -rf "$DEST/node_modules/.bin"
find "$DEST" -type l -delete
if [ -n "$(find "$DEST" -type l -print -quit)" ]; then
    echo "superhive bundle still contains a symlink" >&2
    exit 1
fi

# The same treatment for the pre-compressed siblings. SuperHive ships a .gz
# beside assets it serves compressed, and AAPT reads foo.js.gz as the compressed
# form of foo.js: :app:mergeDebugAssets then fails the whole build with
# "Error: Duplicate resources" for every pair. Measured on 0.8.0, whose web/
# bundle and @fastify/static's test fixtures both carry them.
#
# Only the sibling of a file that exists uncompressed is dropped, and the pair
# is checked rather than assumed: a .gz with no original is a file this bundle
# has but the app needs, so it stays.
dropped=$(find "$DEST" -type f -name '*.gz' -print0 | while IFS= read -r -d '' gz; do
    if [ -e "${gz%.gz}" ]; then printf '%s\n' "$gz"; fi
done | wc -l)
find "$DEST" -type f -name '*.gz' -print0 | while IFS= read -r -d '' gz; do
    [ -e "${gz%.gz}" ] && rm -f "$gz"
done
# Asked of the result, not assumed: a surviving pair is what AAPT refuses, and
# a surviving lone .gz is a file with no original, which is allowed to stay.
leftover=$(find "$DEST" -type f -name '*.gz' -print0 | while IFS= read -r -d '' gz; do
    if [ -e "${gz%.gz}" ]; then printf '%s\n' "$gz"; fi
done)
if [ -n "$leftover" ]; then
    echo "superhive bundle still holds .gz files beside their originals:" >&2
    printf '%s\n' "$leftover" | head -5 >&2
    exit 1
fi
echo "  dropped $dropped pre-compressed sibling(s) AAPT would read as duplicates"

# AAPT drops dot-prefixed asset directories. Everything SuperHive needs to run
# lives under dist/, web/ and the root, none of which has a dot at the front;
# the dot paths that do appear are inside node_modules (.github, .prettierrc,
# .gitkeep) and no runtime code reads them. So the question is not "are there
# any" -- there are 191 on 0.8.0 -- but "would dropping them take a file the
# server imports". Checked against the required list below rather than by
# banning dot paths outright, which is what this did at first and it failed a
# perfectly good bundle.
REQUIRED="dist/cli.js package.json web/index.html node_modules/better-sqlite3/index.js"
for required in $REQUIRED; do
    case "$required" in
        .*|*/.*) echo "superhive bundle: $required starts with a dot, AAPT would drop it" >&2; exit 1 ;;
    esac
done

for required in $REQUIRED; do
    [ -e "$DEST/$required" ] || {
        echo "superhive bundle is missing $required" >&2
        exit 1
    }
done

# The stand-in must not be a no-op: a bundle whose better-sqlite3 directory
# survived an upstream restructure would ship a module that cannot load.
if grep -q "node:sqlite" "$DEST/node_modules/better-sqlite3/index.js"; then
    :
else
    echo "better-sqlite3 stand-in does not use node:sqlite" >&2
    exit 1
fi

echo "Unpacked superhive $VERSION to ${DEST#$ROOT_DIR/} ($(du -sh "$DEST" | cut -f1))"
