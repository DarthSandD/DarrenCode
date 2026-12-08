![DarrenCode hero poster](docs/assets/darrencode-hero.webp)

<h1 align="center">DarrenCode</h1>

<p align="center">
  <strong>VS Code on your phone, with AI agents inside.</strong><br>
  A full VS Code IDE on Android, plus Claude Code and a hosted agent room, in one app.
</p>

<p align="center">
  <a href="https://github.com/DarthSandD/DarrenCode/actions"><img src="https://img.shields.io/github/actions/workflow/status/DarthSandD/DarrenCode/build.yml?style=flat-square&logo=github&label=CI" alt="CI"></a>
  <a href="LICENSE"><img src="https://img.shields.io/github/license/DarthSandD/DarrenCode?style=flat-square" alt="License"></a>
  <a href="https://github.com/DarthSandD/DarrenCode/issues"><img src="https://img.shields.io/github/issues/DarthSandD/DarrenCode?style=flat-square" alt="Issues"></a>
</p>

<p align="center">
  <a href="#what-it-is">What it is</a> •
  <a href="#features">Features</a> •
  <a href="#screenshots">Screenshots</a> •
  <a href="#architecture">Architecture</a> •
  <a href="#getting-started">Getting started</a> •
  <a href="#building-from-source">Build</a> •
  <a href="#documentation">Docs</a> •
  <a href="#license">License</a>
</p>

> **Status: in build, no release yet.** DarrenCode is under active development and has no public release or Play Store listing. What follows describes the app being built, not a download you can install today. To follow progress, watch this repo.

## What it is

DarrenCode is a self-contained agent workspace on your phone: an editor, agent CLIs, and a hosted room, with a server that keeps running while you work.

It starts from [VSCodroid](https://github.com/rmyndharis/VSCodroid), a full VS Code-compatible IDE for Android, and builds on it in the Darren Labs direction: the editor is the workspace, the agents live inside it, and the phone itself hosts the room the agents share.

- **Real VS Code on Android**: Monaco editor, workbench, command palette, and extensions from [Open VSX](https://open-vsx.org), running on your device, not in a cloud.
- **Claude Code inside the editor**: the Claude Code extension installs from Open VSX on first run, so an agent works in the same files you are editing.
- **A room your agents share**: DarrenCode hosts a [StyxRoom](https://github.com/DarthSandD/styxroom) server on the phone, so you and your agents meet in one room, on your own hardware.
- **Models through your own router**: an agent bridge connects the editor to [Styx Router](https://github.com/DarthSandD/styx-router), so the models behind the agents are yours to choose.
- **A server that survives**: a system-owned heartbeat keeps the hosted room alive while the phone idles, backed by a foreground service and restart on boot.

## Features

- **Real VS Code**: Monaco Editor, Workbench UI, Command Palette, and the features you know.
- **Extension support**: install themes, linters, language support, and more from [Open VSX](https://open-vsx.org).
- **Claude Code built in**: the Claude Code extension installs on first run from Open VSX.
- **Agent CLIs on the phone**: Claude CLI and Hermes CLI run natively as ARM64 Linux binaries inside the app.
- **Hosted agent room**: a StyxRoom server runs on the phone, with the room on loopback only.
- **Model routing**: the agent bridge talks to Styx Router, so any model in your router setup can drive the agents.
- **Integrated terminal**: full bash terminal with real PTY support (tmux, bash line editing, and the Node and Python REPLs all work).
- **Batteries included**: Node.js, Python 3, Git, npm, SSH, and essential tools bundled out of the box.
- **Offline-first**: code without an internet connection. Everything runs locally on your device.
- **Mobile-optimised**: Extra Key Row (Ctrl, Alt, Tab, Esc, F1-F12, symbols, cursor trackpad), touch-friendly UI, clipboard bridge.
- **SSH out of the box**: bundled OpenSSH client (`ssh` and `ssh-keygen`, plus `scp` and `sftp`), preconfigured with sane defaults (ed25519, keepalive, `accept-new`).
- **Language picker**: select your languages; Ruby, Java and C/C++ install on demand.
- **Dev server preview**: preview a running dev server in an editor tab beside your code, or hand it to the device's browser. See [Dev Server Preview](docs/USER_GUIDE.md#dev-server-preview) in the user guide for the steps.
- **Interface in your language**: the editor follows the phone's language, in thirteen of them (Chinese Simplified and Traditional, Czech, French, German, Italian, Japanese, Korean, Polish, Portuguese (Brazil), Russian, Spanish, Turkish), with no language pack to install.

## Screenshots

<p align="center">
  <img src="docs/screenshots/03_code_editor.png" alt="Code Editor with Terminal" width="250">
  &nbsp;&nbsp;
  <img src="docs/screenshots/04_extensions.png" alt="Extensions view with the bundled extensions installed" width="250">
  &nbsp;&nbsp;
  <img src="docs/screenshots/02_terminal.png" alt="Terminal" width="250">
</p>

<p align="center">
  <em>Code editor with syntax highlighting</em> · <em>Extensions view, showing the bundled extensions</em> · <em>Terminal with Node.js, Git, and bundled tools</em>
</p>

> These screenshots come from the upstream editor the app is built on. Verified DarrenCode screenshots will replace them once a release build is on a device.

## Architecture

DarrenCode runs a local VS Code Server instance on your Android device. The VS Code Web Client renders inside a WebView, and the VS Code Server (Node.js) runs as a native ARM64 process. The app retains a loopback endpoint and relays HTTP and WebSocket traffic to Node through a private filesystem socket. Alongside it, the app hosts the StyxRoom server and the agent bridge, both bound to loopback only.

```mermaid
flowchart TD
  subgraph APP["Android App (Kotlin)"]
    WV["WebView"]
    WEB["VS Code Web Client (vscode-web)"]
    KEY["Extra Key Row [Tab][Esc][Ctrl][Alt][F1-F12] + cursor trackpad"]
    NODE["Node.js Process (VS Code Server, vscode-reh, ARM64)"]
    REH["VS Code Server (vscode-reh)"]
    EXT["Extension Host"]
    TERM["Terminal (node-pty)"]
    FS["File System / Search"]
    ROOM["StyxRoom Server (loopback only)"]
    BRIDGE["Agent Bridge to Styx Router"]
    WV --> WEB
    NODE --> REH
    REH --> EXT
    REH --> TERM
    REH --> FS
    KEY --> WV
  end
  WEB <--> LOCAL["EditorGateway: 127.0.0.1:PORT<br/>(HTTP + WebSocket)"]
  LOCAL <-->|"Private filesystem socket"| REH
  ROOM <-->|"127.0.0.1:8787"| BRIDGE
```

> For full architecture details, see the [Architecture Design Document](docs/03-ARCHITECTURE.md).

## Requirements

| Requirement  | Minimum                            |
| ------------ | ---------------------------------- |
| Android      | 10 (API 29)                        |
| Architecture | arm64-v8a                          |
| WebView      | Chrome 125+                        |
| RAM          | 4 GB recommended; the editor server's heap limit is set from it |
| Storage      | ~800 MB free to install            |

## Getting started

There is no release to install yet. When the first release ships, this section will carry the install steps. Until then, build from source below.

## Building from source

### Prerequisites

- **Android Studio** with Android API 37 SDK installed.
- **Android NDK** r27+ (for cross-compiling the native addons).
- **CMake** (on PATH, or the Android SDK's `cmake` package; builds libzmq for the Jupyter extension's addon).
- **Python** 3.x (used by the download and verification scripts).
- **Git**.

You do **not** build VS Code locally: the server tree is built once per VS Code version by a separate workflow and fetched as a verified tarball by `scripts/fetch-vscode-oss.sh`.

### Build steps

```bash
# Clone the repository
git clone https://github.com/DarthSandD/DarrenCode.git
cd DarrenCode

# Build the Android app
(cd android && ./gradlew assembleDebug)

# Install on connected device
adb install android/app/build/outputs/apk/debug/app-debug.apk
```

> [!WARNING]
> **The steps above build the Android shell only.** A runnable app also needs the server tree, the Node runtime and the bundled tools, which the `scripts/download-*.sh` scripts fetch. Eight scripts cross-compile with the Android NDK: `scripts/build-native-addons.sh` (which also needs CMake), `scripts/build-glibc-shim.sh`, `scripts/build-exec-trampoline.sh`, `scripts/build-claude-shim.sh`, `scripts/build-termux-exec.sh`, `scripts/build-selfexe-shim.sh`, `scripts/build-move-noreplace.sh` and `scripts/download-java.sh` (which builds the Java pack's `libandroid-spawn.so`). See [CONTRIBUTING.md](CONTRIBUTING.md) for the order to run them in.

## Size estimates

| Metric                                 | Size                 |
| -------------------------------------- | -------------------- |
| Play Store download (core)             | ~210 MB              |
| + Each toolchain (on-demand)           | 11-153 MB per toolchain |
| Free space required to install         | ~800 MB              |
| Extracted to internal storage (core)   | ~603 MB              |
| Extracted, plus Ruby and Java          | ~840 MB              |
| Extracted, plus Ruby, Java and C/C++   | ~1,120 MB            |
| + Codex, on top of any of these        | +395 MB              |

These are the sizes of the files themselves. On disk they take more, because the filesystem rounds every file and folder up to whole blocks. The install figure counts that rounding, plus 16 MiB for generated files and metadata, with a 128 MiB minimum reserve. If space runs short, setup tells you the exact shortfall, and a partial install only needs room for what is still missing.

These figures move with the bundled tree. Measure a fresh installation from the current assets, excluding the translations that are served directly from the APK:

```bash
python3 - <<'PYTHON'
from pathlib import Path
root = Path('android/app/src/main/assets')
files = [p for p in root.rglob('*') if p.is_file() and p.relative_to(root).parts[0] != 'nls']
directories = set()
for path in files:
    for parent in path.parents:
        if parent == root:
            break
        directories.add(parent)
logical = sum(path.stat().st_size for path in files)
overhead = sum(4096 + (-path.stat().st_size) % 4096 for path in files) + 4096 * len(directories)
required = logical + max(128 * 1048576, overhead + 16 * 1048576)
print(f'{logical / 1e6:.0f} MB extracted, fresh gate demands {required / 1e6:.0f} MB')
PYTHON
```

## Contributing

We welcome contributions in code, docs, testing, UX feedback, and bug reports.

```bash
# Get started
git clone https://github.com/DarthSandD/DarrenCode.git
cd DarrenCode

# Read the contributing guide for setup details
# See CONTRIBUTING.md
```

Please read our [Contributing Guide](CONTRIBUTING.md) before submitting a Pull Request.

Quick links:

- Report a bug: [open an issue](https://github.com/DarthSandD/DarrenCode/issues/new?template=bug_report.yml)
- Request a feature: [open an issue](https://github.com/DarthSandD/DarrenCode/issues/new?template=feature_request.yml)
- Documentation: [docs/](docs/)

## Documentation

| Document                                      | Description                                                |
| --------------------------------------------- | ---------------------------------------------------------- |
| [Product Requirements](docs/01-PRD.md)        | Vision, goals, and product scope                           |
| [Software Requirements](docs/02-SRS.md)       | Detailed functional and non-functional requirements        |
| [Architecture (historical)](docs/03-ARCHITECTURE.md) | System design and component architecture            |
| [Technical Spec](docs/04-TECHNICAL_SPEC.md)   | Implementation details and technical decisions             |
| [API Spec](docs/05-API_SPEC.md)               | Internal API and bridge interfaces                         |
| [Security](docs/06-SECURITY.md)               | Security model and threat analysis                         |
| [Testing Strategy](docs/07-TESTING_STRATEGY.md) | Test plan and quality assurance                          |
| [Risk Matrix](docs/08-RISK_MATRIX.md)         | Known risks and mitigation strategies                      |
| [Development Guide](docs/09-DEVELOPMENT_GUIDE.md) | Pointer to CONTRIBUTING.md, which carries the build and contribution steps |
| [Release Plan](docs/10-RELEASE_PLAN.md)       | Release strategy, CI/CD, Play Store                        |
| [User Guide](docs/USER_GUIDE.md)              | How to use DarrenCode (keyboard, terminal, extensions, debugging, SSH) |
| [Milestones](MILESTONES.md)                   | Development milestones M0-M6                               |
| [Glossary](docs/11-GLOSSARY.md)              | Terms and definitions                                      |
| [Implementation Plan](docs/12-IMPLEMENTATION_PLAN.md) | Week-by-week task breakdown with dependencies       |
| [Third-Party Attribution](NOTICE.md)          | Licenses for all bundled software                          |

## Security

If you discover a security vulnerability, please **do not** open a public issue. Instead, see our [Security Policy](SECURITY.md) for responsible disclosure instructions.

## Legal

DarrenCode is a personal fork of [VSCodroid](https://github.com/rmyndharis/VSCodroid) by Yudhi Armyndharis, extended by [Darren Labs](https://darrenlabs.pages.dev/) into an agent workspace. It is **not affiliated with or endorsed by Microsoft Corporation**.

The bundled editor server is built from the MIT-licensed [Code - OSS](https://github.com/microsoft/vscode) source, with this project's Android patches and branding applied before the build. Its licence and third-party notices ship inside the tree, at `android/app/src/main/assets/vscode-reh/LICENSE.txt` and `ThirdPartyNotices.txt`.

- "Visual Studio Code" and "VS Code" are trademarks of Microsoft.
- Uses [Open VSX](https://open-vsx.org) extension registry, not Microsoft Marketplace.
- See [NOTICE.md](NOTICE.md) for third-party attribution.

## License

DarrenCode's **own** source (the Android app, the build scripts, and the bundled configuration) is licensed under the **MIT License**. See [LICENSE](LICENSE).

That licence does not extend to the third-party components DarrenCode downloads or bundles; each carries its own terms, listed in [NOTICE.md](NOTICE.md).

---

<p align="center">
  <a href="https://github.com/DarthSandD/DarrenCode/issues">Issues</a> •
  <a href="https://github.com/DarthSandD/DarrenCode">Source</a> •
  <a href="https://darrenlabs.pages.dev/">Darren Labs</a>
</p>

<p align="center">
  Built by Darren Labs, an agentic AI studio. The developer sets the direction, agents build, and nothing ships until it is checked working.
</p>
