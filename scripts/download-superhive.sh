#!/usr/bin/env bash
set -euo pipefail

# Bundles the StyxRoom CLI so a DarrenCode install can host a Hive Server and
# bring the agent CLIs it already runs into a shared room. StyxRoom is Darren
# Labs' fork of SuperHive (AGPL-3.0; fork at DarthSandD/styxroom), built from
# source so the bundle carries our theme and improvements.
#
# Why a vendored copy rather than installing on device: the app has no npm
# registry access on first run, and the package pulls one native module
# (`better-sqlite3`) whose prebuilt binding is glibc-only. That module is
# replaced below by a stand-in over Node 24's built-in `node:sqlite`, which is
# what `assets/server.js` already uses for the bundled router for the same
# reason. Nothing native is pulled into the build host.
#
# Output: android/app/src/main/assets/usr/share/superhive/, which the ordinary
# `usr` extraction on first run copies to filesDir/usr/share/superhive. The
# bundle path stays `superhive` because server.js starts the Hive Server from
# there; only the source of the bundle changed, from upstream SuperHive to the
# StyxRoom fork.
#
# Pinned to an exact fork commit: StyxRoom's Bridge protocol and its MCP tool
# surface change between minor releases, so an unpinned fetch would make the
# APK's behaviour depend on the day it was built. When the fork advances,
# update REF (and VERSION if the fork bumped it) together.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(dirname "$SCRIPT_DIR")"

REPO="DarthSandD/styxroom"
BRANCH="main"
REF="2ed90a499f968604b0179b153d4b5d5ed7da4c5f"
VERSION="0.1.0"
DEST="$ROOT_DIR/android/app/src/main/assets/usr/share/superhive"
WORK="$ROOT_DIR/toolchains/styxroom-$VERSION"
SRC="$WORK/src"
INSTALL="$WORK/install"

# The one module StyxRoom imports that cannot ship on Android. Kept beside this
# script so the substitution is reviewable rather than generated inline.
SHIM_DIR="$ROOT_DIR/scripts/superhive-sqlite-shim"

have_current() {
    [ -f "$DEST/dist/cli.js" ] || return 1
    [ -f "$DEST/package.json" ] || return 1
    [ -f "$DEST/web/index.html" ] || return 1
    [ -f "$DEST/node_modules/better-sqlite3/index.js" ] || return 1
    [ -f "$DEST/.styxroom-ref" ] || return 1
    [ "$(cat "$DEST/.styxroom-ref")" = "$REF" ] || return 1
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
    echo "styxroom $VERSION ($REF) already unpacked at ${DEST#$ROOT_DIR/}"
    exit 0
fi

rm -rf "$WORK"
mkdir -p "$SRC" "$INSTALL"
echo "Downloading $REPO@$REF"
curl -fsSL -o "$WORK/styxroom.tar.gz" "https://codeload.github.com/$REPO/tar.gz/$REF"
tar -xzf "$WORK/styxroom.tar.gz" -C "$SRC" --strip-components=1

# The fork is a pnpm monorepo. Use corepack's bundled pnpm if pnpm is not
# already on PATH; the build below is the same one the fork's own CI runs.
if ! command -v pnpm >/dev/null 2>&1; then
    corepack enable
    corepack prepare pnpm@10.33.0 --activate
fi

# Install the workspace dependencies. --ignore-scripts on purpose: the root
# prepare hook installs git hooks, and better-sqlite3's install hook runs
# prebuild-install/node-gyp and would either download a glibc binding or try
# to compile on the build host. The shim below replaces the module outright.
echo "Installing styxroom dependencies"
( cd "$SRC" && pnpm install --frozen-lockfile --ignore-scripts >/dev/null )

# Build the distribution: compiles the CLI (tsc), builds the protocol and
# web app, bundles the server (esbuild), and copies web/ and skills/ into
# the package. This produces packages/superhive/dist/cli.js, the entry
# server.js starts on port 8787.
echo "Building styxroom $VERSION"
( cd "$SRC/packages/superhive" && pnpm run build >/dev/null )

[ -f "$SRC/packages/superhive/dist/cli.js" ] || {
    echo "styxroom build produced no dist/cli.js" >&2
    exit 1
}
[ -d "$SRC/packages/superhive/web" ] || {
    echo "styxroom build produced no web/ UI bundle" >&2
    exit 1
}

# Install the built package so its runtime dependencies land as plain files
# (no pnpm symlinks) in node_modules, exactly as `npm install
# superhive@VERSION` did before. This is a two-step pack-then-install, not a
# direct `npm install <local-dir>`: installing a local directory installs
# only the package itself and none of its dependencies (verified on npm
# 10.9.4: `npm install <dir>` adds 1 package, and a second bare `npm
# install` reports "up to date"), which shipped a bundle whose node_modules
# held only the better-sqlite3 shim and crashed at module load on the first
# `ws` import. Installing from a tarball goes through npm's registry path
# and installs the whole dependency tree. Pack with --ignore-scripts so the
# package's prepack hook (which rebuilds the distribution) does not run.
echo "Packing styxroom@$VERSION"
( cd "$SRC/packages/superhive" && npm pack --ignore-scripts --silent >/dev/null )
TARBALLS=( "$SRC/packages/superhive"/styxroom-*.tgz )
[ "${#TARBALLS[@]}" -eq 1 ] || {
    echo "expected exactly one styxroom tarball, found ${#TARBALLS[@]}" >&2
    exit 1
}
echo "Installing styxroom@$VERSION"
( cd "$INSTALL" && npm install --ignore-scripts --omit=dev --no-audit --no-fund \
    "${TARBALLS[0]}" >/dev/null )

[ -f "$INSTALL/node_modules/styxroom/dist/cli.js" ] || {
    echo "styxroom install produced no dist/cli.js" >&2
    exit 1
}

rm -rf "$DEST"
mkdir -p "$DEST"
cp -a "$INSTALL/node_modules/styxroom/." "$DEST/"
cp -a "$INSTALL/node_modules" "$DEST/node_modules"
rm -rf "$DEST/node_modules/styxroom"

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
    echo "styxroom bundle still contains a symlink" >&2
    exit 1
fi

# Android's asset merger treats a file and its pre-compressed twin as the
# same resource, so every .js under web/assets/ fails the build with
# "Duplicate resources" against its .js.gz twin (and likewise
# web/index.html against web/index.html.gz). The server serves the plain
# files and never reads .gz (no reference in dist/), so drop the twins and
# keep only the files the server actually serves.
find "$DEST" -name '*.gz' -delete

# AAPT drops dot-prefixed asset directories. Everything StyxRoom needs to run
# lives under dist/, web/ and the root, none of which has a dot at the front;
# the dot paths that do appear are inside node_modules (.github, .prettierrc,
# .gitkeep) and no runtime code reads them. So the question is not "are there
# any" -- there are 191 on 0.8.0 -- but "would dropping them take a file the
# server imports". Checked against the required list below rather than by
# banning dot paths outright, which is what this did at first and it failed a
# perfectly good bundle.
REQUIRED="dist/cli.js package.json web/index.html node_modules/better-sqlite3/index.js node_modules/ws/package.json node_modules/smol-toml/package.json node_modules/@modelcontextprotocol/sdk/package.json"
for required in $REQUIRED; do
    case "$required" in
        .*|*/.*) echo "styxroom bundle: $required starts with a dot, AAPT would drop it" >&2; exit 1 ;;
    esac
done

for required in $REQUIRED; do
    [ -e "$DEST/$required" ] || {
        echo "styxroom bundle is missing $required" >&2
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

# Pin marker so have_current() rebuilds when the fork advances even if the
# package version did not bump.
printf '%s\n' "$REF" > "$DEST/.styxroom-ref"

echo "Unpacked styxroom $VERSION ($REF) to ${DEST#$ROOT_DIR/} ($(du -sh "$DEST" | cut -f1))"
