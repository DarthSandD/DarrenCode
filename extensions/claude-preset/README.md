# Claude preset for DarrenCode

`CLAUDE.md` here is the canonical copy of the DarrenCode Claude preset:
Karpathy coding guidelines in plain words, merged with Darren's working
rules.

Wiring, already in place: the same file ships in the first-run seed at
`android/app/src/main/assets/seed/home/dot-claude/CLAUDE.md`.
`FirstRunShellConfig.seedUserConfigImpl` copies `seed/home/dot-claude` to
`home/.claude` on first run, file by file, only when the destination file
is absent. So Claude Code picks the preset up as `~/.claude/CLAUDE.md` on
a fresh install, the user can edit it, and upgrades never overwrite the
edited copy.

Two consequences worth knowing:

- Existing installs keep their current `~/.claude/CLAUDE.md`. The seed
  never replaces a file the user already has, so this preset reaches new
  installs only. Pushing it to existing installs would need a deliberate
  migration in the setup code, with the user's old file preserved.
- Keep the two copies identical. Edit this file, then copy it over the
  seed file (or the reverse), in the same change.
