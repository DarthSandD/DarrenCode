#!/usr/bin/env bash
# Regression tests for the Styx Router config guardrail in download-styx-router.sh.
# Runs the script against fake bundle trees in a temp dir, never against the
# real bundle and never against the network for the guarded cases.
# Usage: bash scripts/test-download-styx-router-guardrail.sh
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(dirname "$SCRIPT_DIR")"
FAILURES=0

make_fake_root() {
    local root="$1"
    mkdir -p "$root/scripts" "$root/toolchains"
    cp "$SCRIPT_DIR/download-styx-router.sh" "$root/scripts/"
}

# The pin and the version have_current() compares, read from the script under
# test rather than written here. A fixture that hardcodes them answers a
# different question than the script asks: it went stale twice, once when the
# fork started its own version tree at 0.1.0 (this wrote 0.5.123) and once when
# the pin marker check arrived, and each time the "current tree" case stopped
# being current, fell through to the download, and hit the network from a test
# that is documented never to touch it.
pinned_ref() {
    sed -n 's/^REF="\([0-9a-f]*\)"$/\1/p' "$1"
}
pinned_version() {
    sed -n 's/^VERSION="\([^"]*\)"$/\1/p' "$1"
}

make_current_tree() {
    local dest="$1" script="$2" ref version
    ref="$(pinned_ref "$script")"
    version="$(pinned_version "$script")"
    [ -n "$ref" ] && [ -n "$version" ] || {
        echo "could not read REF/VERSION from $script" >&2
        return 1
    }
    mkdir -p "$dest/app/dot-next-cli-build"
    touch "$dest/cli.js" "$dest/app/custom-server.js" "$dest/app/dot-next-cli-build/BUILD_ID"
    printf '{"version":"%s"}' "$version" > "$dest/package.json"
    printf '%s\n' "$ref" > "$dest/.styx-router-ref"
}

dest_of() {
    echo "$1/android/app/src/main/assets/usr/share/styx-router"
}

check() {
    local name="$1"; shift
    if "$@"; then
        echo "PASS: $name"
    else
        echo "FAIL: $name"
        FAILURES=$((FAILURES + 1))
    fi
}

# Case 1 (D1 regression): current-version tree holding runtime state must be
# caught, backed up, and refused, not exited early as already unpacked.
T1="$(mktemp -d)"
make_fake_root "$T1"
D1="$(dest_of "$T1")"
make_current_tree "$D1" "$T1/scripts/download-styx-router.sh"
printf 'SECRET-STATE' > "$D1/config.json"
mkdir -p "$D1/db"
printf 'DB-STATE' > "$D1/db/data.sqlite"
OUT1="$(bash "$T1/scripts/download-styx-router.sh" 2>&1)"; CODE1=$?
check "D1: current tree with state exits 1" test "$CODE1" -eq 1
check "D1: refusal mentions config/state" grep -q "holds config/state" <<<"$OUT1"
check "D1: state backed up" test "$(find "$T1/toolchains/styx-router-backups" -type f | wc -l)" -eq 2
check "D1: backup holds config.json content" grep -rq "SECRET-STATE" "$T1/toolchains/styx-router-backups"
check "D1: backup holds db/data.sqlite content" grep -rq "DB-STATE" "$T1/toolchains/styx-router-backups"
rm -rf "$T1"

# Case 2: current-version clean tree still exits 0 as already unpacked.
T2="$(mktemp -d)"
make_fake_root "$T2"
D2="$(dest_of "$T2")"
make_current_tree "$D2" "$T2/scripts/download-styx-router.sh"
OUT2="$(bash "$T2/scripts/download-styx-router.sh" 2>&1)"; CODE2=$?
check "clean current tree exits 0" test "$CODE2" -eq 0
check "clean current tree says already unpacked" grep -q "already unpacked" <<<"$OUT2"
check "clean current tree creates no backup" test ! -e "$T2/toolchains/styx-router-backups"
rm -rf "$T2"

# Case 3: stale tree holding runtime state is still caught before any wipe.
T3="$(mktemp -d)"
make_fake_root "$T3"
D3="$(dest_of "$T3")"
mkdir -p "$D3/app"
touch "$D3/cli.js"
printf '{"version":"0.5.120"}' > "$D3/package.json"
printf 'API-KEY-STATE' > "$D3/api-keys.json"
OUT3="$(bash "$T3/scripts/download-styx-router.sh" 2>&1)"; CODE3=$?
check "stale tree with state exits 1" test "$CODE3" -eq 1
check "stale tree state backed up" grep -rq "API-KEY-STATE" "$T3/toolchains/styx-router-backups"
rm -rf "$T3"

if [ "$FAILURES" -gt 0 ]; then
    echo "$FAILURES regression case(s) failed"
    exit 1
fi
echo "All Styx Router guardrail regression cases passed"
