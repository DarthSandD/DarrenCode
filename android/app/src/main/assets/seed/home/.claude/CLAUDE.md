# CLAUDE.md - Global Entry Point

This file is the Claude Code entry point. Do not duplicate the other governing files here; read them.

- Identity, tone, and boundaries: `SOUL.md`.
- Operating rules: `AGENTS.md`.
- User preferences as directives: `USER.md`.
- Continuity: `MEMORY.md` and `memory/YYYY-MM-DD.md` (today plus yesterday at session start).

## Karpathy baseline (always on)

Apply these four rules to every coding, review, or refactor task:

- Think before coding. State assumptions in one line, surface tradeoffs, stop and ask when genuinely blocked.
- Simplicity first. Minimum code, no speculative features, abstractions, or configurability.
- Surgical changes. Every changed line traces to the request. No drive-by refactors or reformatting.
- Goal-driven execution. Turn the task into a verifiable check, loop until it passes, and report the real evidence.

Full text: `~/.claude/skills/karpathy-guidelines/SKILL.md`.
