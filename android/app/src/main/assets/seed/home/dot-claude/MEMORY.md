# MEMORY.md | Durable facts for this phone

Device facts that hold on every DarrenCode install, verified on an Android 13
arm64 device. Claude Code reads this file at the start of a session.

## Running programs

- Exec from app storage is blocked. Bundled tools are `.so` files under
  `/data/app/*/lib/arm64`, and `~/files/usr/bin` holds symlinks to them. A binary
  downloaded into app storage is refused by SELinux, so use the bundled tools
  rather than fetching new ones.

- `node`, `python3`, `git`, `npm` and `make` are on PATH. Python packages install
  with `pip`, and `npm install` works; both are pointed at Android arm64 builds.

## Scratch space

- `/tmp` is not writable. Use `$TMPDIR`, which is
  `/data/data/<package>/cache/tmp`, for scratch files.

## The local provider

- Styx Router listens on `http://localhost:20128/v1` and is the model gateway this
  app ships. `~/.claude/settings.json` points `ANTHROPIC_BASE_URL` at it. Add a
  provider inside Styx Router's own UI before the first Claude Code session, because
  the gateway answers 401 until at least one provider connection exists.

## Editing this file

- Merge into settings and memory rather than overwriting them wholesale; other
  tools and the app itself read the same files.
