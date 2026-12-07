# SuperHive extension for DarrenCode

Opens the SuperHive room this phone hosts, from the editor side bar.

## What it is

- Activity bar icon (hive cell) with a `SuperHive Room` side bar view.
- The view probes the Hive Server the app starts on launch
  (`127.0.0.1:8787`, started by `android/app/src/main/assets/server.js`)
  and shows whether it is running, starting, or down.
- `SuperHive: Open Room` opens the room in the browser at
  `http://127.0.0.1:8787/`. `SuperHive: Recheck Server Status` probes again.
- Loopback only: the host setting accepts `127.0.0.1`, `localhost`, or
  `::1` only, and any other value falls back to `127.0.0.1`. The port
  setting defaults to 8787 and falls back to it when out of range.

## Google Drive Sync

The same view has a Drive Sync section, so the backup lives in the
editor instead of the command line:

- Status line: signed in to Google Drive as an account, or not signed
  in, plus the last backup in Drive (name and time) or "No backup in
  Drive yet."
- `Sign in with Google` runs the one-tap OAuth flow: it opens the
  Google sign-in link in the browser, catches the reply on loopback,
  and saves the refresh token at `~/.config/darrencode/`
  `drive-credentials.json`, mode 0600. No Cloud Console, no Playground,
  no token to copy by hand.
- `Backup now` exports the `~/.superhive` snapshot and uploads it to
  the `DarrenCode SuperHive` folder in Drive.
- `Restore` downloads the newest Drive backup, verifies its checksums
  and row counts, and restores it into `~/.superhive` atomically, so a
  failure before the swap leaves the live room untouched. Restore
  refuses while the server is still answering: stop SuperHive first
  (`hive stop`, or stop the app), then press Restore again.
- `Refresh` re-reads the sign-in and the last backup. Drive status is
  not polled on the 30 second room timer: every check exchanges a
  token and calls Drive, so it runs on first show, on demand, and after
  each Drive action.

The section runs the Python scripts in `scripts/` through the phone's
`python3`, reusing the same code as the command line (`drive_auth.py`
for sign-in and status, `drive_sync.py` for upload, list, and
download, `superhive_backup.py` for export, verify, and restore).
Those four files are copies of the canonical files in
`scripts/superhive-drive-sync/` and must stay byte-identical to them:
the extension is the copy that actually runs on the phone, so a drift
between the two is a live bug. `scripts/test-superhive-extension-`
`drive.mjs` checks the identical copies as part of its run.

## Why the room opens in the browser, not inside the view

The Hive Server answers every HTML response with
`frame-ancestors 'none'` (measured in superhive 0.8.0,
`dist/server/index.js`), so a browser refuses to show the web UI inside
any iframe, including a VS Code webview. Framing it was tried on paper
and is refused by the server itself. The view is therefore a status
panel with an Open button, and the room runs as its own browser page,
where the terminal-started agents and the web UI share the
`~/.superhive` database, as `server.js` documents.

## Wiring (coordinator step, no code change needed)

Copy this directory into the bundled extensions the first-run setup
extracts:

```sh
cp -a extensions/superhive \
  android/app/src/main/assets/extensions/vscodroid.vscodroid-superhive-1.0.0
```

`FirstRunSetup` enumerates `assets/extensions` and extracts every entry,
so no installer change is needed. `ClaudeExtensionInstaller` is not the
right place: it downloads a proprietary extension from Open VSX at
first run, while this one is the app's own code, shipped in the APK
like the other `vscodroid.*` extensions. `check-bundled-extensions.py`
is scoped to the Open VSX list and excludes `vscodroid.*`, so no list
change is needed there either.

## Verification

- `node --check extension.js` passes.
- `scripts/check-extension.py` passes against `VSCODE_VERSION` (1.141.2).
- The entry point was loaded under a stubbed `vscode` module and
  exercised: activation registers the view and both commands, the probe
  reports a live server as running and a closed port as down, and a
  non-loopback host setting falls back to 127.0.0.1.
- `scripts/test-superhive-extension-drive.js` drives the Drive section
  under the same stubbed `vscode`: sign-in builds a Google URL with the
  real client ID and opens it in the browser, backup calls export then
  upload, restore calls download then verify then restore, a restore
  refused while the server runs says to stop it first, and the status
  shows signed-in as an account versus not signed in. It also checks
  the bundled scripts are byte-identical to
  `scripts/superhive-drive-sync/`.
- Not verified: the room rendering on a real phone, the webview panel
  itself inside the app, and a live Google sign-in, upload, and
  download. Those need the APK on a device and Darren tapping the
  sign-in link.
