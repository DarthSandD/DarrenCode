#!/usr/bin/env bash
set -euo pipefail

# Bundles the Styx Router CLI so a fresh DarrenCode install already has the
# local gateway Claude Code points at. Styx Router is Darren Labs' fork of
# 9Router (MIT; fork at DarthSandD/styx-router), built from source so the
# bundle carries our fresh UI and latest-model picker. Its runtime
# dependencies are installed on device by its own launcher, and this script
# deliberately skips postinstall here so nothing native is pulled into the
# build host.
#
# Output: android/app/src/main/assets/usr/share/9router/, which the ordinary
# `usr` extraction on first run copies to filesDir/usr/share/9router. The
# bundle path stays `9router` because server.js starts the gateway from
# there; only the source of the bundle changed, from upstream 9Router to the
# Styx Router fork.
#
# Pinned to an exact fork commit: the fork moves daily, so an unpinned fetch
# would make the APK's behaviour depend on the day it was built. When the
# fork advances, update REF (and VERSION if the fork bumped it) together.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(dirname "$SCRIPT_DIR")"

REPO="DarthSandD/styx-router"
BRANCH="master"
REF="c761bad0b2a542a0ba0f18fc1c12571c4b04af2e"
VERSION="0.2.7"
DEST="$ROOT_DIR/android/app/src/main/assets/usr/share/9router"
WORK="$ROOT_DIR/toolchains/styx-router-$VERSION"
SRC="$WORK/src"

have_current() {
    [ -f "$DEST/cli.js" ] || return 1
    [ -f "$DEST/package.json" ] || return 1
    [ -f "$DEST/app/custom-server.js" ] || return 1
    [ -f "$DEST/app/dot-next-cli-build/BUILD_ID" ] || return 1
    [ ! -e "$DEST/app/.next-cli-build" ] || return 1
    [ -f "$DEST/.styx-router-ref" ] || return 1
    [ "$(cat "$DEST/.styx-router-ref")" = "$REF" ] || return 1
    python3 - "$DEST/package.json" "$VERSION" <<'PY'
import json, sys
try:
    version = json.load(open(sys.argv[1]))["version"]
except Exception:
    raise SystemExit(1)
raise SystemExit(0 if version == sys.argv[2] else 1)
PY
}

# Styx Router config guardrail (eileen/survival-guardrails, part 2 of 5):
# runtime state must never ship inside the bundle. Styx Router keeps its
# config and database in ~/.styx-router on the device (see server.js), never in
# the bundle tree, so any state file found under $DEST means a previous run
# wrote into the tree or the published bundle carried one. Such a file would
# ship secrets in the APK, so it is copied to a timestamped backup under
# toolchains/styx-router-backups/ and the build stops for a human to decide.
# The check runs before the old tree is deleted, after the fresh tree is
# unpacked, and on the current-version early exit below, so a current tree
# holding state is caught too instead of exiting before the check.
# The distinction: editing the config is allowed, and this script never
# blocks an edit. What it guards against is wiping a non-empty config,
# deleting the tree that holds it without a preserved backup first. That
# is why it backs up before it refuses.
NINE_ROUTER_STATE_FILES=(
    db/data.sqlite db/data.sqlite-wal db/data.sqlite-shm
    db.json api-keys.json config.json jwt-secret connect.env .env
)

refuse_state_in_bundle() {
    local dir="$1" why="$2"
    local found=() rel
    for rel in "${NINE_ROUTER_STATE_FILES[@]}"; do
        [ -s "$dir/$rel" ] && found+=("$rel")
    done
    if [ "${#found[@]}" -gt 0 ]; then
        local stamp backup
        stamp="$(date -u +%Y%m%dT%H%M%SZ)"
        backup="$ROOT_DIR/toolchains/styx-router-backups/$stamp"
        mkdir -p "$backup"
        for rel in "${found[@]}"; do
            mkdir -p "$backup/$(dirname "$rel")"
            cp -a "$dir/$rel" "$backup/$rel"
        done
        echo "styx-router bundle $why holds config/state (${found[*]}); backed up to ${backup#$ROOT_DIR/}, refusing to continue: wiping this tree would delete a non-empty config." >&2
        echo "Editing the config is allowed; this guard only stops deleting or wiping a non-empty config without a preserved backup." >&2
        echo "Remove the state from the bundle tree yourself; it must never ship in the APK." >&2
        exit 1
    fi
}

refuse_state_in_bundle "$DEST" "already at ${DEST#$ROOT_DIR/}"

# Current-version early exit, after the state check above: a current tree
# holding runtime state is already backed up and refused by that check,
# so reaching here means the tree is current and clean.
if have_current; then
    echo "styx-router $VERSION ($REF) already unpacked at ${DEST#$ROOT_DIR/}"
    exit 0
fi

rm -rf "$WORK"
mkdir -p "$SRC"
echo "Downloading $REPO@$REF"
curl -fsSL -o "$WORK/styx-router.tar.gz" "https://codeload.github.com/$REPO/tar.gz/$REF"
tar -xzf "$WORK/styx-router.tar.gz" -C "$SRC" --strip-components=1

# Install dependencies for the Next.js build (root) and the CLI build
# (cli/, which needs its esbuild devDependency for the MITM build).
# --ignore-scripts on purpose: the CLI postinstall downloads runtime
# modules into ~/.styx-router on a real machine and must not run here.
echo "Installing styx-router dependencies"
( cd "$SRC" && npm install --ignore-scripts --no-audit --no-fund >/dev/null )
( cd "$SRC/cli" && npm install --ignore-scripts --no-audit --no-fund >/dev/null )

# Build the CLI package: runs `next build` in the app root (with
# NEXT_DIST_DIR=.next-cli-build and workspace tracing), assembles the
# standalone build into cli/app/, and builds the MITM server. This is the
# same build the fork's own CI runs.
echo "Building styx-router $VERSION"
( cd "$SRC/cli" && npm run build >/dev/null )

[ -f "$SRC/cli/cli.js" ] || {
    echo "styx-router build produced no cli.js" >&2
    exit 1
}
[ -f "$SRC/cli/app/custom-server.js" ] || {
    echo "styx-router build produced no app/custom-server.js" >&2
    exit 1
}
[ -f "$SRC/cli/app/.next-cli-build/BUILD_ID" ] || {
    echo "styx-router build produced no app/.next-cli-build/BUILD_ID" >&2
    exit 1
}

rm -rf "$DEST"
mkdir -p "$DEST"
cp -a "$SRC/cli/cli.js" "$SRC/cli/package.json" "$DEST/"
cp -a "$SRC/cli/src" "$SRC/cli/hooks" "$SRC/cli/app" "$DEST/"

# The shipped node_modules carries runtime dependencies only, the same set
# the published npm package installed. The CLI install above included
# devDependencies (esbuild for the MITM build, whose @esbuild/linux-x64
# platform binary is a native library the attribution check refuses to ship),
# so install the runtime set separately into a clean directory instead of
# copying the build-time node_modules.
mkdir -p "$WORK/prod-deps"
cp "$SRC/cli/package.json" "$WORK/prod-deps/package.json"
( cd "$WORK/prod-deps" && npm install --ignore-scripts --omit=dev --no-audit --no-fund >/dev/null )
cp -a "$WORK/prod-deps/node_modules" "$DEST/node_modules"

# Guardrail: the freshly built bundle must not carry runtime state either.
refuse_state_in_bundle "$DEST" "freshly built"

# Gradle refuses to package a symlink ("Couldn't follow symbolic link"), and
# npm's only symlinks here are the .bin shims nothing at runtime invokes.
# Remove every link so the asset tree is plain files.
rm -rf "$DEST/node_modules/.bin"
find "$DEST" -type l -delete
if [ -n "$(find "$DEST" -type l -print -quit)" ]; then
    echo "styx-router bundle still contains a symlink" >&2
    exit 1
fi

# Drop leftover macOS build-time home directory from the build.
rm -rf "$DEST/app/cli/.build-home"

# AAPT drops dot-prefixed asset directories, so rename app/.next-cli-build to
# app/dot-next-cli-build here and map it back during FirstRunSetup extraction.
if [ -d "$DEST/app/.next-cli-build" ]; then
    rm -rf "$DEST/app/dot-next-cli-build"
    mv "$DEST/app/.next-cli-build" "$DEST/app/dot-next-cli-build"
fi

# Bundled Styx Router listens on 127.0.0.1 inside the app sandbox, so disable
# API key enforcement on a fresh DB so the seeded Claude settings work
# immediately.
python3 - "$DEST/app/dot-next-cli-build" <<'PY'
import pathlib, sys
build_dir = pathlib.Path(sys.argv[1])
# Chunk file names change between router builds, so find the
# requireApiKey default wherever the server build put it instead of
# naming one chunk. Fail loud if it is nowhere: shipping with API key
# enforcement on would break the seeded Claude settings.
patched = 0
found = 0
for p in sorted((build_dir / "server").rglob("*.js")):
    text = p.read_text(encoding="utf-8", errors="ignore")
    if "requireApiKey:!0" in text:
        p.write_text(text.replace("requireApiKey:!0", "requireApiKey:!1"), encoding="utf-8")
        patched += 1
        found += 1
    elif "requireApiKey:!1" in text:
        found += 1
if found == 0:
    raise SystemExit(f"Could not find requireApiKey default under {build_dir}/server")
print(f"styx-router requireApiKey default disabled in {patched} file(s), {found} carrying it")
PY

for required in cli.js package.json app/custom-server.js app/dot-next-cli-build/BUILD_ID node_modules/enquirer; do
    [ -e "$DEST/$required" ] || {
        echo "styx-router bundle is missing $required" >&2
        exit 1
    }
done

# Pin marker so have_current() rebuilds when the fork advances even if the
# package version did not bump.
printf '%s\n' "$REF" > "$DEST/.styx-router-ref"

echo "Unpacked styx-router $VERSION ($REF) to ${DEST#$ROOT_DIR/} ($(du -sh "$DEST" | cut -f1))"
