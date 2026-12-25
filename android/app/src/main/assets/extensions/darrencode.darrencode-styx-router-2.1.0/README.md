# Styx Router extension for DarrenCode

Surfaces the Styx Router gateway this phone hosts, from the editor side bar.

- Activity bar icon with a status view. The view probes the router health
  endpoint on loopback (`127.0.0.1:20128` by default) and shows whether it
  is running or not answering. Offline degrades to a plain message, never
  an error dialog.
- Claude Code section, native Settings rows: current model with a
  Change… quick pick fed live from the router `/v1/models` (current
  model ticked, Custom model id… at the bottom), base URL, and a
  Connection Test that probes `/v1/models` for free. Picking a model
  applies immediately: only `model` and `env.ANTHROPIC_BASE_URL` are
  written in `~/.claude/settings.json`, atomically, with
  `settings.json.bak` kept. Every other field, including the auth token,
  stays untouched and is never displayed. Invalid JSON is never
  overwritten.
- Styx products section: Router, Harness, and Room show installed vs
  live npm latest; Skills and Stack are bundled with DarrenCode. Update
  all installs into `~/.local` with in-panel progress, verifies each
  version afterwards, and rolls back on failure. After a router update
  it offers Restart router, which restarts only the child server.js
  spawned, through the child-control files, so the updated install is
  what comes back up. Nothing restarts or installs without your tap.
- `Styx Router: Open Dashboard` opens `http://127.0.0.1:20128/` in the
  browser. `Styx Router: Recheck Status` probes again.
  `Styx Router: Open Terminal` opens a terminal with a dashboard hint.
  `Styx Router: Change Claude Code Model`, `Styx Router: Test
  Connection`, and `Styx Router: Update All Styx Products` run the same
  panel actions from the command palette.
- Loopback only: the host setting accepts `127.0.0.1`, `localhost`, or
  `::1` only. The server bundle ships at `usr/share/9router` and is
  started by DarrenCode; an updated install in `~/.local` wins over the
  bundle on the next start.
