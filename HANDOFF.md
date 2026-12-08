# Handoff

Written 2026-12-06 on the phone, for a desktop agent picking this up.

Read this before touching the repo. It records what is done, what is blocked,
and the two things that cannot be worked around from a phone.

## Where the tree is

- Branch: `fix-docs-clean`, pushed, working tree clean except one untracked
  directory (`branding/linkedin/`, unrelated).
- `main` and `feat/public-ready` are both behind it.
- PR #1 (`fix-docs-clean` -> `main`) is open and is now much larger than the
  docs-only change it was opened for.

```
a3c02ee4 Add a workflow that clears artifacts when the storage quota fills
31480a63 Rename the settings a user sees from vscodroid to darrencode
e12addb3 Lead the about disclaimer with DarrenCode, not the fork name
9d85a747 docs: add background-kill and phantom-process troubleshooting
b2333f95 Match the 416 by its code, not a constant Android does not have
18851b6e Make the build usable by anyone, not only this phone
```

## The blocker: GitHub Actions minutes

`DarthSandD/DarrenCode` is **private**. December used **1,944 of the 2,000**
included minutes. When a private repo exhausts them, GitHub kills the job
mid-run with:

```
The runner has received a shutdown signal...
Process completed with exit code 143.
```

Six consecutive builds died this way at ~10 minutes, all during the Code-OSS
`nls` step, all after typecheck had passed with 0 errors. **It is not a code
failure.** Do not go looking for one.

Resolutions, cheapest first:

1. Wait for the January reset. Costs nothing.
2. Enable spending on the account (Settings -> Billing). A full attempt is
   roughly 25-30 ARM minutes.
3. Build from a clean public mirror. See the warning below before doing this.

### Why the repo must not simply be flipped public

The personal seed `MEMORY.md` was stripped in `18851b6e`, **but it is still in
git history** in `f5159e14` and `18851b6e`. It carries, in plain text: a
Telegram user id, the key path for this machine's file-upload tool and its
connected-account id, the GitHub identity, and the layout of the local agent
tooling. Run `git log -S` against the seed path at that commit to see it; it is
deliberately not reproduced here.

A public repo does not become private again in any meaningful sense: forks,
clones and caches survive the flip.

If a public build mirror is wanted, it must be a **fresh history** with those
commits rewritten out, not a visibility flip on this repo.

## The blocker: signed release APK

`scripts/check-device-run-record.py` fails on every commit since the seed work:

```
android/app/src/main  record 818fc74afeb4, HEAD d6a4a32e89c1
android/app/src/androidTest record dfc15f24dd7d, HEAD 77142d8eee35
```

The release workflow refuses to build without a record that certifies this
tree. Only `scripts/device-test.sh --instrumented` writes it, and it needs a
real arm64 Android device or emulator. The phone has no `adb`.

To produce a signed release:

1. Boot an arm64 AVD.
2. `bash scripts/fetch-vscode-oss.sh && bash scripts/package-assets.sh`
3. `bash scripts/device-test.sh --instrumented --device <serial>`
4. Commit the `DEVICE_RUN_RECORD` it writes, alone.
5. Tag `v*` and push. `release.yml` signs and publishes.

Signing also needs the `release` environment secrets (`KEYSTORE_BASE64`,
`KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`). Check they exist before
promising anything.

## What is done

- **Claude Code installs itself.** `ClaudeExtensionInstaller` fetches
  `anthropic.claude-code@2.1.334` (alpine-arm64) from Open VSX on first run,
  verifies publisher/name/version in the unpacked manifest, and lists it in
  `extensions.json`. Never reinstalls one the user removed. Runs from
  `continueAfterSetup` on a background thread.
- **Styx Router is bundled** with no providers. The first walkthrough step tells the
  user to add one at `http://localhost:20128`; the gateway answers 401 until
  they do.
- **Branding** reads DarrenCode everywhere a user looks: app label, notification
  channel, palette command titles, extension display names, About dialog, all
  14 locales.
- **Settings keys renamed** `vscodroid.*` -> `darrencode.*` for the four a user
  sees: `server.heapCeilingMb`, `antigravity.runEngine`,
  `layout.compactScreen`, `layout.autoHideSideBar`. Every reader accepts both
  spellings, so a value saved before the rename still applies. The app prunes
  the stale `compactScreen` line because it owns that key.
- **Phantom process handling came from upstream** (`f8b1b385`): budgets at soft
  10 / error 14 / hard 32 in `assets/process-monitor.js`. Nothing to do here.

## What is open

- **UI/UX pass for phone screens.** Not started. The existing work is real:
  compact activity bar, side bar that closes on file open when the screen is
  narrow (`smallestScreenWidthDp < 600`), paged extra key row with long-press
  alternates. Read `assets/extensions/vscodroid.vscodroid-welcome-1.10.0/extension.js`
  and `kotlin/com/vscodroid/keyboard/ExtraKeyRow.kt` before adding anything.
- **Surviving Android's killer.** The architecture is already correct:
  `START_STICKY`, `foregroundServiceType="specialUse"`, ongoing notification,
  5-restart watchdog (`NodeService`). What is missing is the
  battery-optimisation exemption, which is the actual cause of OEM kills. Not
  started.
- **Full `vscodroid` removal.** Load-bearing internals stay on purpose:
  `~/.vscodroid/` home directory (~571 sites in app code, 1579 in tests),
  `com.vscodroid` package, `vscodroid.*` command ids, extension directory
  names. Renaming the home directory would orphan every existing install's
  projects, toolchains and extensions. Do not start this without a migration
  plan.
- **Upstream v1.12.0 not merged.** Four commits behind, including
  `43c121b6` which fixes the two `SafQueuedWriteBackTest` flakes seen in CI.

## Verified locally

These pass on this tree, run from the repo root:

```
python3 scripts/check-welcome-claims.py
python3 scripts/check-translatable-strings.py
python3 scripts/check-extension-updates.py
python3 scripts/check-workflow-steps.py
python3 scripts/check-build-steps.py
node scripts/test-welcome.js
node scripts/test-process-monitor-extension.js
```

`node scripts/test-platform-fix.js` fails on one assertion, and it failed before
any of this work: it expects `/data/user/0/...` and gets `/data/data/...` on
this device. It is an environment path assumption, not a defect in the engine
gate. Confirm on a Linux desktop before assuming it still stands.

## Two things not to do

- Do not label a debug APK as a release. The debug build is
  (`applicationIdSuffix = ".debug"`, no R8, no signing config) and it is not
  interchangeable with a release artefact.
- Do not reverse engineer and rebrand Claude Code. It is proprietary Anthropic
  software; that request was refused and the refusal stands.
