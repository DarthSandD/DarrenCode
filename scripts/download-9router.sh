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
    [ -f "$DEST/app/custom-server.js" ] || return 1
    [ -f "$DEST/app/dot-next-cli-build/BUILD_ID" ] || return 1
    [ ! -e "$DEST/app/.next-cli-build" ] || return 1
    python3 - "$DEST/package.json" "$VERSION" <<'PY'
import json, sys
try:
    version = json.load(open(sys.argv[1]))["version"]
except Exception:
    raise SystemExit(1)
raise SystemExit(0 if version == sys.argv[2] else 1)
PY
}

# 9Router config guardrail (eileen/survival-guardrails, part 2 of 5):
# runtime state must never ship inside the bundle. 9Router keeps its config
# and database in ~/.9router on the device (see server.js), never in the
# bundle tree, so any state file found under $DEST means a previous run wrote
# into the tree or the published tarball carried one. Such a file would ship
# secrets in the APK, so it is copied to a timestamped backup under
# toolchains/9router-backups/ and the build stops for a human to decide.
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
        backup="$ROOT_DIR/toolchains/9router-backups/$stamp"
        mkdir -p "$backup"
        for rel in "${found[@]}"; do
            mkdir -p "$backup/$(dirname "$rel")"
            cp -a "$dir/$rel" "$backup/$rel"
        done
        echo "9router bundle $why holds config/state (${found[*]}); backed up to ${backup#$ROOT_DIR/}, refusing to continue: wiping this tree would delete a non-empty config." >&2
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

# Guardrail: the published tarball must not carry runtime state either.
refuse_state_in_bundle "$DEST" "freshly unpacked"

# Gradle refuses to package a symlink ("Couldn't follow symbolic link"), and
# npm's only symlinks here are the .bin shims nothing at runtime invokes.
# Remove every link so the asset tree is plain files.
rm -rf "$DEST/node_modules/.bin"
find "$DEST" -type l -delete
if [ -n "$(find "$DEST" -type l -print -quit)" ]; then
    echo "9router bundle still contains a symlink" >&2
    exit 1
fi

# Drop leftover macOS build-time home directory from the published tarball.
rm -rf "$DEST/app/cli/.build-home"

# AAPT drops dot-prefixed asset directories, so rename app/.next-cli-build to
# app/dot-next-cli-build here and map it back during FirstRunSetup extraction.
if [ -d "$DEST/app/.next-cli-build" ]; then
    rm -rf "$DEST/app/dot-next-cli-build"
    mv "$DEST/app/.next-cli-build" "$DEST/app/dot-next-cli-build"
fi

# Bundled 9Router listens on 127.0.0.1 inside the app sandbox, so disable API
# key enforcement on a fresh DB so the seeded Claude settings work immediately.
python3 - "$DEST/app/dot-next-cli-build" <<'PY'
import pathlib, sys
build_dir = pathlib.Path(sys.argv[1])
patched = 0
for rel in ("server/middleware.js", "server/chunks/9100.js"):
    p = build_dir / rel
    if not p.is_file():
        raise SystemExit(f"Missing expected 9router server file: {p}")
    text = p.read_text(encoding="utf-8")
    if "requireApiKey:!0" in text:
        p.write_text(text.replace("requireApiKey:!0", "requireApiKey:!1"), encoding="utf-8")
        patched += 1
    elif "requireApiKey:!1" not in text:
        raise SystemExit(f"Could not find requireApiKey default in {p}")
if patched == 0:
    print("9router requireApiKey default already disabled")
PY

for required in cli.js package.json app/custom-server.js app/dot-next-cli-build/BUILD_ID node_modules/enquirer; do
    [ -e "$DEST/$required" ] || {
        echo "9router bundle is missing $required" >&2
        exit 1
    }
done

echo "Unpacked 9router $VERSION to ${DEST#$ROOT_DIR/} ($(du -sh "$DEST" | cut -f1))"
