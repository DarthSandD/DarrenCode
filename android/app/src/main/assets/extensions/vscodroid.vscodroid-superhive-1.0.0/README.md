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
- Not verified: the room rendering on a real phone, and the webview
  panel itself inside the app. That needs the APK on a device.
