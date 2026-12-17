---
name: styxstack
description: Invoke the whole Styx stack as one skill. Check stack health, route a model through Styx Router, open StyxRoom, run the Styx harness, and load skills from the library.
category: agents
---

# StyxStack

The Styx stack is four local parts that act as one product inside DarrenCode:

- Styx Router, model gateway on http://127.0.0.1:20128/. OpenAI-compatible
  base URL http://127.0.0.1:20128/v1. Health: GET /health, models: GET /v1/models.
- StyxRoom, agent room on http://127.0.0.1:8787/. Shared graph memory in
  SQLite, private scope per agent, Drive backup and restore.
- Styx Harness, coding agent CLI. `styx repl` for interactive work,
  `styx run --task "..." --output-format json` for scripted runs. Exact
  approvals, plan mode, checkpoints, bounded memory with inbox approval.
- Styx Skills, SKILL.md library under ~/.claude/skills and ~/.styx/skills.
  Metadata loads first, bodies load on invocation only.

## When to use

- Before a model call, check the router answers. If it does not, say so
  plainly instead of retrying blindly.
- For multi-agent work, open the room and check who is inside before
  delegating.
- For coding tasks with approvals, prefer the harness so every edit and
  command is exact-approved and replayable.
- When a task matches an installed skill, load that skill body and follow it.

## Rules

- Loopback only. Never point stack calls at a remote host.
- Learning never grants authority. Proposed memories and skills wait in the
  inbox for human approval.
- Report health honestly: live, down, or not checked. Never invent a status.
