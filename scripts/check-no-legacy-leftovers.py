#!/usr/bin/env python3
"""Fail if the pre-rename product or upstream maintainer name reappears outside the allowlist.

DarrenCode is independent; the old name survives only where removing it
would break attribution or existing installs:

- Attribution: LICENSE and NOTICE.md only
- Migration fallbacks marked legacy-allowlist with a removal TODO:
  legacy deep-link scheme, old settings key, old home directory,
  frozen legacy shell blocks, pre-rename signing env names, and the
  tests that exercise those fallbacks.

Any other occurrence, in any file, fails. Porting upstream code must
rebrand on the way in; this gate is what proves it happened.
"""

import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
PATTERN = re.compile(r"vscodroid|rmyndharis", re.IGNORECASE)

ALLOWLIST = {
    # Attribution, legally required, minimal and factual.
    "LICENSE",
    "NOTICE.md",
    # Migration fallbacks, each marked legacy-allowlist with a dated TODO.
    "android/app/build.gradle.kts",
    "android/app/src/main/AndroidManifest.xml",
    "android/app/src/main/assets/platform-fix.js",
    "android/app/src/main/kotlin/com/darrencode/setup/FirstRunShellConfig.kt",
    "android/app/src/main/kotlin/com/darrencode/setup/LegacyShellBlocks.kt",
    "android/app/src/main/kotlin/com/darrencode/setup/SetupSettingsMigrator.kt",
    "android/app/src/test/kotlin/com/darrencode/setup/SettingsMigrationTest.kt",
    "android/app/src/test/kotlin/com/darrencode/setup/TruncatedRepairRetryTest.kt",
    "android/app/src/test/kotlin/com/darrencode/setup/StartupDirGuardTest.kt",
    "android/app/src/test/kotlin/com/darrencode/setup/WriteLockSymlinkSerializationTest.kt",
    "android/app/src/main/assets/extensions/darrencode.darrencode-process-monitor-1.4.9/extension.js",
    "android/app/src/main/assets/extensions/darrencode.darrencode-saf-bridge-1.12.9/extension.js",
    "android/app/src/main/assets/extensions/darrencode.darrencode-serve-network-1.3.3/extension.js",
    "android/app/src/main/assets/extensions/darrencode.darrencode-welcome-1.10.1/extension.js",
    "android/app/src/main/kotlin/com/darrencode/setup/BundledExtensionPlanner.kt",
    # This gate names the pattern it bans.
    "scripts/check-no-legacy-leftovers.py",
}

SKIP_DIRS = {".git", "node_modules", "toolchains", "server"}


def main() -> int:
    failures = []
    allowed = 0
    for path in sorted(ROOT.rglob("*")):
        if not path.is_file() or SKIP_DIRS & set(path.relative_to(ROOT).parts):
            continue
        rel = path.relative_to(ROOT).as_posix()
        if PATTERN.search(rel):
            failures.append(f"{rel}: path carries the old name")
            continue
        try:
            text = path.read_text(encoding="utf-8")
        except (UnicodeDecodeError, ValueError):
            continue
        hits = len(PATTERN.findall(text))
        if not hits:
            continue
        if rel in ALLOWLIST:
            allowed += hits
        else:
            failures.append(f"{rel}: {hits} occurrence(s) outside the allowlist")
    if failures:
        print("FAIL pre-rename leftovers found:")
        for line in failures:
            print(" ", line)
        return 1
    print(f"OK no leftovers outside the allowlist ({allowed} allowlisted occurrences)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
