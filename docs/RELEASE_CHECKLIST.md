# Release checklist

Gate for calling a DarrenCode build stable. Every box checked with live evidence, not memory.

## Code
- [ ] Zero open PRs intended for the release; superseded PRs closed with reason.
- [ ] Main CI fully green: Lint, Build Debug APK, R8/Shrinker, Unit Tests, codeoss.
- [ ] Upstream VSCodroid delta checked; good changes ported, skips logged in UPSTREAM_SYNC.md.
- [ ] Styx pins match latest published npm; extension UI native theme/font guard passes.

## Installer
- [ ] Manifest has no accessibility service, notification listener, or sensitive-data permissions.
- [ ] Installer-surface guard passes; package, versionName/versionCode, pinned signing cert verified on the APK file itself.
- [ ] APK installs on Darren's phone without Play Protect hard block (phone verdict, never claimed from CI).

## Features on device
- [ ] Gear menu: Settings, Background Survival, Backup & Restore reachable.
- [ ] Background Survival one-button flow reaches Protected; screen-off agent run survives.
- [ ] Backup -> restore round-trip on device; secrets absent from archive.
- [ ] Styx panels match default theme and follow a theme change.

## Downloads the app depends on
- [ ] `python3 scripts/check-wheelhouse-live.py` passes: every wheelhouse.json URL and the wheels release assets resolve.
- [ ] Toolchain packs and Code-OSS tarball URLs resolve with pinned digests.

## Release artefacts
- [ ] CHANGELOG cut as dated version section; version bumped consistently.
- [ ] Final APK uploaded, size and SHA-256 recorded, obsolete Drive builds purged only after phone verification.
- [ ] Issue #16 commented with merge list, CI split, APK link, residual risks.
