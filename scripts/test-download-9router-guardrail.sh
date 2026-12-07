#!/usr/bin/env bash
# Regression tests for the 9Router config guardrail in download-9router.sh.
# Runs the script against fake bundle trees in a temp dir, never against the
# real bundle and never against the network for the guarded cases.
# Usage: bash scripts/test-download-9router-guardrail.sh
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(dirname "$SCRIPT_DIR")"
FAILURES=0

make_fake_root() {
    local root="$1"
    mkdir -p "$root/scripts" "$root/toolchains"
    cp "$SCRIPT_DIR/download-9router.sh" "$root/scripts/"
}

make_current_tree() {
    local dest="$1"
    mkdir -p "$dest/app/dot-next-cli-build"
    touch "$dest/cli.js" "$dest/app/custom-server.js" "$dest/app/dot-next-cli-build/BUILD_ID"
    printf '{"version":"0.5.123"}' > "$dest/package.json"
}

dest_of() {
    echo "$1/android/app/src/main/assets/usr/share/9router"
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
make_current_tree "$D1"
printf 'SECRET-STATE' > "$D1/config.json"
mkdir -p "$D1/db"
printf 'DB-STATE' > "$D1/db/data.sqlite"
OUT1="$(bash "$T1/scripts/download-9router.sh" 2>&1)"; CODE1=$?
check "D1: current tree with state exits 1" test "$CODE1" -eq 1
check "D1: refusal mentions config/state" grep -q "holds config/state" <<<"$OUT1"
check "D1: state backed up" test "$(find "$T1/toolchains/9router-backups" -type f | wc -l)" -eq 2
check "D1: backup holds config.json content" grep -rq "SECRET-STATE" "$T1/toolchains/9router-backups"
check "D1: backup holds db/data.sqlite content" grep -rq "DB-STATE" "$T1/toolchains/9router-backups"
rm -rf "$T1"

# Case 2: current-version clean tree still exits 0 as already unpacked.
T2="$(mktemp -d)"
make_fake_root "$T2"
D2="$(dest_of "$T2")"
make_current_tree "$D2"
OUT2="$(bash "$T2/scripts/download-9router.sh" 2>&1)"; CODE2=$?
check "clean current tree exits 0" test "$CODE2" -eq 0
check "clean current tree says already unpacked" grep -q "already unpacked" <<<"$OUT2"
check "clean current tree creates no backup" test ! -e "$T2/toolchains/9router-backups"
rm -rf "$T2"

# Case 3: stale tree holding runtime state is still caught before any wipe.
T3="$(mktemp -d)"
make_fake_root "$T3"
D3="$(dest_of "$T3")"
mkdir -p "$D3/app"
touch "$D3/cli.js"
printf '{"version":"0.5.120"}' > "$D3/package.json"
printf 'API-KEY-STATE' > "$D3/api-keys.json"
OUT3="$(bash "$T3/scripts/download-9router.sh" 2>&1)"; CODE3=$?
check "stale tree with state exits 1" test "$CODE3" -eq 1
check "stale tree state backed up" grep -rq "API-KEY-STATE" "$T3/toolchains/9router-backups"
rm -rf "$T3"

if [ "$FAILURES" -gt 0 ]; then
    echo "$FAILURES regression case(s) failed"
    exit 1
fi
echo "All 9Router guardrail regression cases passed"
