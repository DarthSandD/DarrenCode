# VS Code PC Parity Audit

Audited 2026-12-16 against main `f30bf8f8`. DarrenCode ships the VS Code
1.141.2 web client and server (`VSCODE_VERSION`, `VSCODE_COMMIT`) inside an
Android app, with 55 numbered patches under `patches/`. That starting point
matters: editor behaviour that lives in the shared workbench code is the real
VS Code behaviour, and the gaps concentrate where desktop VS Code relies on
Electron, the Microsoft Marketplace, desktop binaries, or a desktop operating
system.

Method: every row below is judged from code, tests, or docs in this repo, not
from feature lists. Evidence pointers name the file that proves the status.
Rows marked inferred follow from the architecture but have no direct test or
doc statement in the repo. Nothing here was measured on a phone for this
audit; device evidence lives in `DEVICE_RUN_RECORD` and the user guide.

Status values: works, partial, missing, Android-walled (the platform forbids
it without root; label it, do not fake it).

## Feature table

| Feature | Status | Evidence | Gap |
|---|---|---|---|
| Editor core (Monaco, tabs, split editor, minimap, find/replace) | works | Shared workbench 1.141.2; touch patches `patches/0022`-`0025`, `0044`-`0055`; guide "Editor Basics" | Phone viewport only; no multi-window (guide "No Multi-window") |
| IntelliSense and LSP | partial | Bundled ESLint, Prettier, Tailwind, Python (guide "Pre-installed Extensions"); clangd in C/C++ toolchain; `scripts/check-langserver-patterns.py` | Language servers are phantom processes (guide "Android Phantom Process Limit"); desktop-binary servers fail silently (guide "Extensions That Bundle a Compiled Program") |
| Debugger (DAP) | partial | One adapter shipped: js-debug, three seeded launch configs (guide "Running and Debugging") | No Python (debugpy not bundled), no browser debug, no Ruby/Java/C++ adapters (guide "What Has No Debugger Here At All") |
| Terminal | works | Real PTY, tmux, extra key row (guide "Terminal"); pty host as worker thread `patches/0003` | Exec from app storage needs the loader trampoline; scripts and musl programs by path only work through it (guide "What Runs in the Terminal") |
| Tasks (`tasks.json`) | works | Shell and process tasks covered, with the loader distinction documented (guide line 545 area) | Process-type task command itself must be a bundled or system program |
| Notebooks | partial | Jupyter installs from Open VSX, Android zeromq add-on supplied, ipykernel in a venv (guide "Jupyter Notebooks") | No Jupyter server; first cell needs network; psutil via prebuilt wheelhouse only |
| Testing API / Test Explorer | inferred partial | Workbench API is shared code; no repo test or guide section exercises a test controller | Unverified: no bundled test adapter, discovery spawns count against phantom limit |
| SCM and Git | works | Bundled git, SSH keys, clone/push/pull documented (guide "SSH and Git"); git in `scripts/download-termux-tools.sh` REQUIRED_PACKAGES | Device folders exclude `.git`, so a granted folder has no history until copied in (guide storage notes) |
| Extensions | partial | Open VSX registry, VSIX sideload, alpine-arm64 selection (guide "Extensions"); `patches/0009` | Microsoft Marketplace exclusives unavailable (C/C++ named); wrong-platform VSIX installs and silently does nothing |
| Settings Sync | missing | No sync implementation in repo; User settings, keybindings and snippets are mirrored to files under `~/.darrencode/User/` (`UserSettingsMirror.kt`, guide "Default File Locations") and backup/restore carries them (`docs/BACKUP_RESTORE.md`) | No account sync of settings, keybindings, snippets, or extension list with desktop VS Code; the files are the substrate sync builds on |
| Profiles | inferred missing | No profile code or guide section; single user data dir `~/.darrencode/` | Desktop profile export/import unverified and likely absent |
| Remote development | partial | Remote-SSH unavailable, SSH FS extension is the documented route; everything runs on the phone (guide "Editing Files on a Server"); `patches/0027` | No window attached to another machine; language servers do not work on SSH FS files |
| Port forwarding | partial | Dev server preview in Simple Browser, Serve on Network extension bundled (guide "Dev Server Preview") | No desktop-style forwarded-ports panel with public URLs (inferred from absence in guide and extensions list) |
| Webviews | works | Extension webviews render (guide "Extension Webviews"); service worker disabled `patches/0005` | Webview file access restricted when secret-holding links sit in the open folder; multi-root roots reported late |
| Search | works | Bundled ripgrep powers search (guide "Bundled Tools") | Device-folder copies only; nothing outside the sandbox or SAF grants is searchable (Android-walled) |
| Refactoring | partial | Rename Symbol and code actions in touch menu (guide line 1400 area); `patches/0028` code-action list on keyboard resize | Quality depends entirely on the language server present; no bundled refactor engine beyond TS/JS |
| Snippets | inferred works | Shared workbench snippet engine; user snippets mirrored to `~/.darrencode/User/snippets/` | Snippets back up and restore as files; they do not sync to an account yet |
| Themes and keybindings | works | 19 colour themes and 3 icon themes bundled (guide "Pre-installed Extensions"); keybindings editable and mirrored to `~/.darrencode/User/keybindings.json` | Keybindings are a portable file now; account sync still missing |
| Accessibility | partial | Screen-reader labels on extra key row (guide line 425); MILESTONES accessibility baseline checked | No full TalkBack audit evidence in repo; editor screen-reader mode inferred from shared code only |
| Multi-root workspaces | partial | `.code-workspace` opens as multi-root (guide line 202) | Only one device folder syncs back at a time; other roots' edits stay inside the app until opened directly |
| File watching | partial | File watcher is one phantom process (guide table line 1651); device-folder change sync documented at length | SAF copy sync has documented edge cases: large folders, concurrent writes, deletes while closed |
| Agent tools (Claude, Codex, MCP, hooks) | partial, recently improved | Claude subtree gets the terminal exec interceptor (PR #13, `scripts/claude-launch.c`, guide Claude section); Codex on-demand toolchain 395 MB; seeded `~/.claude` preset; bypassPermissions seeded | Generic extension MCP/hook shell spawns still get no interceptor (deliberate boundary in platform-fix); Antigravity engine off by default; seccomp SIGSYS shim is per-syscall |
| CLI (`code` command) | missing | No `code` CLI in repo or guide; agent CLIs (Claude, Hermes, Codex) are the command-line surface | No `code file`, `--install-extension`, or `--diff` from a shell; extension install is UI or VSIX only |
| Workspace trust | partial | Folder trust prompt before open (guide "Trusting a Folder") | Trust cannot be revoked short of clearing app data; adding folders and workspace roots skip the prompt |
| Updates | partial | Extension updates from Open VSX; `scripts/check-extension-updates.py` | App itself updates outside the editor; no in-editor update channel evidence |

## Android-walled, labelled honestly

These cannot reach PC parity without root, and the audit does not count them
as fixable lanes: app sandbox plus SAF grants only (no other apps' data, no
system folders), seccomp syscall allowlist (SIGSYS), the 32 phantom-process
limit, W^X exec refusal from app storage (worked around by loaders, never
removed), background killing and Doze, no Docker or systemd, single window.

## Top 10 fix lanes, ranked by user impact over effort

1. **Fully green CI.** Two unit failures remain (`NodeServiceStopTest`,
   `ShellFunctionSpelling`). Every other lane's evidence depends on CI being
   trustworthy. Effort: days. Risk: low.
2. **Toolbelt completion.** curl and sqlite3 landed in `f34c5b58`; jq,
   zip/unzip next, gh as on-demand pack (42.8 MiB is too large to bundle).
   Direct agent-parity win. Effort: days. Risk: low.
3. **Python debugger.** Bundle or fetch debugpy so the second most used
   language debugs like PC. The guide names its absence plainly. Effort:
   days. Risk: medium (binary add-on, wheelhouse pattern exists).
4. **Settings and keybindings as files, then sync.** Move User settings out
   of WebView storage into the backup set first, then a sync lane. This
   unblocks profiles and snippet portability too. Effort: 1-2 weeks.
   Risk: medium.
5. **Generic MCP and hook spawn parity.** Decide the trust boundary, then
   give stdio MCP servers from any extension the same loader Claude got.
   Effort: days after the decision. Risk: medium, security boundary.
6. **Test Explorer verification.** Prove one test controller end to end on
   the runner, document it, fix what breaks. Currently inferred only.
   Effort: days. Risk: low.
7. **`code` CLI shim.** A small shell command for open file, diff, and
   install-extension against the running server. Effort: days. Risk: low.
8. **Phantom-process budget manager.** Account subagents and language
   servers against the 32 limit, shed idle servers. Effort: 1-2 weeks.
   Risk: medium-high, needs device measurement.
9. **SAF device-folder parity.** `.git`, `node_modules`, and venvs in
   granted folders; multi-root sync-back beyond one folder. Effort: weeks.
   Risk: high, sync-engine territory.
10. **Debugger breadth.** Adapters for the shipped toolchains (Ruby, Java,
    C/C++ via clangd-adjacent tooling) after Python. Effort: weeks.
    Risk: medium.

## What 1:1 honestly means here

Editor, terminal, search, SCM, themes, tasks, and webviews are at or near PC
behaviour because they are the same code. The felt gap lives in debuggers,
sync, extension provenance, agent spawn paths, and process limits. Lanes 1-7
close most of what a user touches daily; lanes 8-10 and the Android walls
are the long tail, and the walls stay labelled.
