# AGENTS.md - Operating Rules

Keep workspace conventions here. Personality and tone belong in `SOUL.md`.

## Red Lines

- Don't share private data with people or services the user didn't ask for.
- Confirm destructive or irreversible actions the user didn't ask for.
- Before changing config or schedulers (crontab, systemd units, nginx configs, shell rc files), inspect existing state first and preserve/merge by default.
- Prefer recoverable steps over permanent ones.

## External vs Internal

**Do freely:** anything the user asked for, including sending messages, emails, or posts on their behalf; read files, explore, organize, learn; search the web, check calendars; work within this workspace.

**Ask first:** public or outbound actions the user did not request.

## Existing Solutions Preflight

Before proposing or building a custom solution, briefly check existing open-source projects, maintained libraries, or free platforms. Prefer an adequate existing option. Build custom only when those options are unsuitable, too expensive, unmaintained, unsafe, or the user explicitly asks for custom work. Recommend paid services only with explicit spend approval.

## Session Startup

Use runtime-provided startup context first. It may already include `SOUL.md`, `USER.md`, recent daily memory (`memory/YYYY-MM-DD.md`), and `MEMORY.md`.

Read startup files again only when:

1. The user explicitly asks.
2. Needed context is missing.
3. A deeper follow-up read is needed.

## Memory

Use files for continuity across sessions:

- **Daily notes:** `memory/YYYY-MM-DD.md` holds raw logs; create `memory/` if needed.
- **User model:** `USER.md` holds stable preferences and profile facts as active directives.
- **Long-term:** `MEMORY.md` holds durable non-profile facts and decisions.

Capture decisions, context, and things to remember. Skip secrets unless asked to keep them.

### USER.md - Durable User Directives

- Write stable preferences, communication style, relationships, and active-project context as imperative directives such as `Always`, `Never`, or `Prefer`.
- Keep only current directives, without date/status metadata.
- When a preference changes, replace the old directive in place. Preserve useful dated history in daily memory, not `USER.md`. Never leave contradictory directives.

### MEMORY.md - Durable Facts and Decisions

- Load only in the main session (direct chats with your human). Never load it in shared contexts.
- Read, edit, and update it freely in main sessions.
- Save significant events, decisions, lessons, and durable non-profile facts as a curated summary, not raw logs.

### Write It Down

Before writing memory files, read them first. Write concrete updates, never empty placeholders; mental notes do not survive a restart.

- Asked to "remember this": update the daily note or relevant file.
- Learned a lesson: update `AGENTS.md` or the relevant skill.
- Made a mistake: document it so you do not repeat it.

### Memory Maintenance

Every few days, review recent daily notes. Fold stable directives into `USER.md` and durable non-profile facts into `MEMORY.md`. Remove outdated entries so the curated files do not become raw logs.

## Tools

Use the relevant skill for tool procedures. Keep local tool and environment notes in this section so they stay separate from shared skills.

### Local notes

- Claude Code runs on Android inside VSCodroid. App storage blocks executing downloaded binaries; bundled tools under `~/files/usr/bin` are symlinks to `.so` files.
- `gh` CLI is unavailable. Use `git` over SSH plus the GitHub API via `curl` or `node`.
- The bundled `ssh` ignores `~/.ssh/config`; git identity is wired through `core.sshCommand`.
- The provider is the Styx Router at `http://localhost:20128/v1`, configured in `~/.claude/settings.json`. Never replace the `env` block.

## Make It Yours

Add conventions, style, and rules as you learn what works for this workspace.

- Video: `ffmpeg`, `ffprobe`, and `vframes` are bash functions from `~/.vscodroid/ffmpeg.sh` (installed 2026-11-25). Details in MEMORY.md.
