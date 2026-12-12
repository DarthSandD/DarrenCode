#!/usr/bin/env bash
set -euo pipefail

# Bundles the Claude Code extension from Open VSX so a fresh DarrenCode install
# already has it, instead of Darren having to install it by hand from the
# extension store every time.
#
# Why a download at build time rather than a committed tree: the extension is
# 183 MB as a .vsix and 416 MB extracted, almost all of it the bundled Claude
# CLI binary (resources/native-binary/claude). Committing that tree would put
# 416 MB of a third party's binary into git on every version bump. Downloading
# it here keeps the repository a pin (version + sha256) and the bytes a build
# product, the same arrangement download-superhive.sh uses for the SuperHive
# CLI and download-extensions.sh uses for the other Open VSX extensions.
#
# Why NOT in download-extensions.sh's EXTENSIONS list: that list is held to
# the notices table by check-bundled-extensions.py, and its licence rule only
# admits MIT, Apache-2.0, BSD-2-Clause, BSD-3-Clause and ISC. Claude Code is
# proprietary ("© Anthropic PBC. All rights reserved."), so it cannot join
# that list without widening a licence rule that is deliberately narrow. It is
# bundled here instead, under Anthropic's own terms, with the licence recorded
# in NOTICE.md beside the MIT table rather than as a row in it. Bundling a
# proprietary extension is Darren's call: the build.yml comment that used to
# say "Claude Code is no longer bundled" recorded the opposite decision, and
# this script reverses it at his request, because he installs the extension
# from the store on every fresh install anyway.
#
# Output: android/app/src/main/assets/extensions/Anthropic.claude-code-2.1.337/,
# which the ordinary `extensions` extraction on first run copies to
# filesDir/home/.darrencode/extensions. The directory name must match the
# manifest exactly (BundledExtensionVersionTest reads publisher, name and
# version from package.json and compares): the publisher is "Anthropic" with
# a capital A, so the directory keeps it.
#
# Platform: the .vsix is the alpine-arm64 target. That is the build the VS Code
# server on the phone runs: ARM64, and the bundled CLI is a musl binary, which
# is why the musl loader ships beside it (build-claude-shim.sh) and why the
# extension's own binary is found at resources/native-binary/claude.
#
# Pinned to an exact version: the extension's model catalogue and its CLI are
# versioned together, so an unpinned install would make the APK's behaviour
# depend on the day it was built.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(dirname "$SCRIPT_DIR")"

VERSION="2.1.337"
# The sha256 of the .vsix as published on Open VSX, measured from the download
# itself. Bump the version and the digest together; the download below verifies
# against this value and fails the build on a mismatch.
SHA256="b1b5df3be22111a129120504772683d4d68743c0566de4163ad246c0fd3299b3"
VSIX_URL="https://open-vsx.org/api/Anthropic/claude-code/alpine-arm64/${VERSION}/file/Anthropic.claude-code-${VERSION}@alpine-arm64.vsix"
DEST="$ROOT_DIR/android/app/src/main/assets/extensions/Anthropic.claude-code-${VERSION}"
WORK="$ROOT_DIR/toolchains/claude-code-$VERSION"

have_current() {
    [ -f "$DEST/package.json" ] || return 1
    [ -f "$DEST/extension.js" ] || return 1
    [ -f "$DEST/resources/native-binary/claude" ] || return 1
    python3 - "$DEST/package.json" "$VERSION" <<'PY'
import json, sys
try:
    pkg = json.load(open(sys.argv[1]))
except Exception:
    raise SystemExit(1)
ok = (
    pkg.get("version") == sys.argv[2]
    and pkg.get("publisher") == "Anthropic"
    and pkg.get("name") == "claude-code"
)
raise SystemExit(0 if ok else 1)
PY
}

if have_current; then
    echo "claude-code $VERSION already unpacked at ${DEST#$ROOT_DIR/}"
    exit 0
fi

rm -rf "$WORK"
mkdir -p "$WORK"
echo "Downloading claude-code@$VERSION"
curl -fsSL -o "$WORK/claude-code.vsix" "$VSIX_URL"

echo "$SHA256  $WORK/claude-code.vsix" | sha256sum -c - || {
    echo "claude-code $VERSION sha256 mismatch; refusing to bundle" >&2
    exit 1
}

rm -rf "$WORK/extracted"
mkdir -p "$WORK/extracted"
unzip -q "$WORK/claude-code.vsix" -d "$WORK/extracted"

[ -f "$WORK/extracted/extension/package.json" ] || {
    echo "claude-code vsix produced no extension/package.json" >&2
    exit 1
}
[ -f "$WORK/extracted/extension/extension.js" ] || {
    echo "claude-code vsix produced no extension/extension.js" >&2
    exit 1
}
[ -f "$WORK/extracted/extension/resources/native-binary/claude" ] || {
    echo "claude-code vsix produced no bundled CLI binary" >&2
    exit 1
}

rm -rf "$DEST"
mkdir -p "$(dirname "$DEST")"
mv "$WORK/extracted/extension" "$DEST"

# Drop the audio-capture native module. It links ALSA (libasound.so.2), which
# Bionic does not have, so the glibc shim cannot forward its 49 snd_pcm_*
# symbols anywhere and the build refuses to ship it. Audio capture is voice
# input, a side feature that cannot run on Android's audio stack anyway, and
# the extension loads it lazily behind a try/catch that returns null when the
# file is absent, so the rest of the extension works without it.
rm -rf "$DEST/resources/audio-capture"

# The .vsix ships no NLS bundles and its manifest uses no %placeholders%, so
# there is nothing to translate and nothing for the locale checks to resolve.
# The licence is Anthropic's own proprietary text, recorded in NOTICE.md; it
# is deliberately not added to the MIT table that check-bundled-extensions.py
# matches against the download-extensions.sh list.

have_current || {
    echo "claude-code $VERSION unpacked but failed verification" >&2
    exit 1
}
echo "claude-code $VERSION unpacked at ${DEST#$ROOT_DIR/}"
