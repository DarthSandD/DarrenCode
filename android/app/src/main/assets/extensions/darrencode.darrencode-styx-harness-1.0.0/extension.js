'use strict';

const vscode = require('vscode');
const crypto = require('crypto');

// Styx Harness is the Darren Labs coding agent CLI (Python, stdlib only).
// This extension is the visible door to it inside DarrenCode: an activity
// bar view, a terminal that starts `styx repl` when the CLI is on PATH,
// and an about panel. The harness source is not copied in here; the
// launcher script under scripts/ documents the expected install shape.
const VIEW_TYPE = 'styxHarness.about';
const COMMAND_TERMINAL = 'darrencode.styxHarness.openTerminal';
const COMMAND_ABOUT = 'darrencode.styxHarness.showAbout';

function openTerminal() {
    const terminal = vscode.window.createTerminal({ name: 'Styx Harness' });
    terminal.show();
    // Run the REPL when present; otherwise say plainly what is missing
    // instead of failing with a bare command-not-found.
    terminal.sendText(
        'if command -v styx >/dev/null 2>&1; then styx repl; ' +
        'else echo "Styx harness CLI (styx) is not on PATH yet."; ' +
        'echo "Install it, then run: styx repl"; ' +
        'echo "From a source checkout: pip install -e .  (package: styx-harness-ide)"; fi'
    );
}

function page(template) {
    const nonce = crypto.randomBytes(16).toString('base64');
    return template.split('NONCE').join(nonce);
}

class HarnessViewProvider {
    resolveWebviewView(view) {
        view.webview.options = { enableScripts: true };
        view.webview.html = page(VIEW_HTML);
        view.webview.onDidReceiveMessage((message) => {
            if (message.command === 'terminal') { openTerminal(); }
            if (message.command === 'about') { showAbout(); }
        });
    }
}

function showAbout() {
    const panel = vscode.window.createWebviewPanel(
        'styxHarness.aboutPanel',
        'Styx Harness: Parity and About',
        vscode.ViewColumn.One,
        { enableScripts: true }
    );
    panel.webview.html = page(ABOUT_HTML);
    panel.webview.onDidReceiveMessage((message) => {
        if (message.command === 'terminal') { openTerminal(); }
    });
}

const VIEW_HTML = "<!DOCTYPE html>\n<html lang=\"en\">\n<head>\n<meta charset=\"UTF-8\">\n<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; style-src 'unsafe-inline'; script-src 'nonce-NONCE';\">\n<meta name=\"viewport\" content=\"width=device-width, initial-scale=1.0\">\n<style>\nbody { font-family: var(--vscode-font-family); font-size: var(--vscode-font-size); color: var(--vscode-foreground); background: #0B1226; padding: 14px; margin: 0; }\n.card { border: 1px solid #22304f; border-left: 3px solid #5EE7FF; border-radius: 8px; padding: 12px; background: rgba(94,231,255,0.04); }\nh2 { font-size: 14px; margin: 0 0 4px 0; color: #5EE7FF; }\nh3 { font-size: 12px; margin: 14px 0 6px 0; color: #A78BFA; text-transform: uppercase; letter-spacing: 0.06em; }\np, li { line-height: 1.55; }\np { margin: 0 0 10px 0; }\nul { margin: 0 0 10px 0; padding-left: 18px; }\nbutton { background: #123a4d; color: #5EE7FF; border: 1px solid #5EE7FF; border-radius: 6px; padding: 6px 12px; margin: 0 8px 8px 0; cursor: pointer; font: inherit; }\nbutton:hover { background: #174a61; }\nbutton.secondary { background: transparent; color: #A78BFA; border-color: #A78BFA; }\nbutton:disabled { opacity: 0.45; cursor: default; }\n.muted { color: var(--vscode-descriptionForeground); }\n.ok { color: #5EE7FF; font-weight: 600; }\n.down { color: #A78BFA; font-weight: 600; }\ncode { color: #5EE7FF; }\n</style>\n</head>\n<body>\n<div class=\"card\">\n<h2>Styx Harness</h2>\n<p class=\"muted\">Darren Labs coding agent CLI. One runtime, exact approvals, and a session log you can replay.</p>\n<p>\n<button id=\"terminal\">Open Terminal (styx repl)</button>\n<button id=\"about\" class=\"secondary\">Show Parity and About</button>\n</p>\n<h3>What it does</h3>\n<ul>\n<li>Native tool loop: read, edit, write, glob, grep, and bash, all scoped to the workspace.</li>\n<li>Exact approvals: a yes covers one exact command or one exact edit, nothing wider.</li>\n<li>Plan mode, permission rules, hooks, and shadow-git checkpoints with files-only restore.</li>\n<li>Bounded memory with staged approval, SKILL.md skills loaded only when invoked, and an MCP stdio client.</li>\n<li>Append-only event log per session, with replay and hash-chain verification.</li>\n<li>Routes through Styx Router by default, or another provider you configure.</li>\n</ul>\n<p class=\"muted\">Parity target: the same capabilities as the Claude Code and Hermes CLIs, counted as delivered only when the stage test passes live.</p>\n</div>\n<script nonce=\"NONCE\">\n(function () {\n    var vscode = acquireVsCodeApi();\n    document.getElementById('terminal').addEventListener('click', function () { vscode.postMessage({ command: 'terminal' }); });\n    document.getElementById('about').addEventListener('click', function () { vscode.postMessage({ command: 'about' }); });\n})();\n</script>\n</body>\n</html>";
const ABOUT_HTML = "<!DOCTYPE html>\n<html lang=\"en\">\n<head>\n<meta charset=\"UTF-8\">\n<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; style-src 'unsafe-inline'; script-src 'nonce-NONCE';\">\n<meta name=\"viewport\" content=\"width=device-width, initial-scale=1.0\">\n<style>\nbody { font-family: var(--vscode-font-family); font-size: var(--vscode-font-size); color: var(--vscode-foreground); background: #0B1226; padding: 14px; margin: 0; }\n.card { border: 1px solid #22304f; border-left: 3px solid #5EE7FF; border-radius: 8px; padding: 12px; background: rgba(94,231,255,0.04); }\nh2 { font-size: 14px; margin: 0 0 4px 0; color: #5EE7FF; }\nh3 { font-size: 12px; margin: 14px 0 6px 0; color: #A78BFA; text-transform: uppercase; letter-spacing: 0.06em; }\np, li { line-height: 1.55; }\np { margin: 0 0 10px 0; }\nul { margin: 0 0 10px 0; padding-left: 18px; }\nbutton { background: #123a4d; color: #5EE7FF; border: 1px solid #5EE7FF; border-radius: 6px; padding: 6px 12px; margin: 0 8px 8px 0; cursor: pointer; font: inherit; }\nbutton:hover { background: #174a61; }\nbutton.secondary { background: transparent; color: #A78BFA; border-color: #A78BFA; }\nbutton:disabled { opacity: 0.45; cursor: default; }\n.muted { color: var(--vscode-descriptionForeground); }\n.ok { color: #5EE7FF; font-weight: 600; }\n.down { color: #A78BFA; font-weight: 600; }\ncode { color: #5EE7FF; }\n</style>\n</head>\n<body>\n<div class=\"card\">\n<h2>Styx Harness: Parity and About</h2>\n<p>Styx is a local-first AI coding harness from Darren Labs. The CLI (<code>styx repl</code>, <code>styx run</code>) and the desktop app drive the same bounded tool-calling loop, the same policy engine, and the same append-only event log.</p>\n<h3>Parity bar</h3>\n<p>The bar is the combined capability of the Claude Code CLI and the Hermes CLI, working the way they work: terminal first, inline diffs, exact-approval cards, plan view, slash commands, and visible learning through memory, skills, and session history. A capability counts as delivered only when its acceptance test passes live, not when the code merely exists.</p>\n<h3>Inside</h3>\n<ul>\n<li>Tools: read with snapshots, exact-text edit, write, glob, grep, bash behind policy and exact approval.</li>\n<li>Control plane: permission rules, settings scopes with trust gating, deterministic hooks, plan mode, checkpoints.</li>\n<li>Context engine: instruction hierarchy with caps, bounded auto-memory, repo map, progressive skill loading, MCP client, staged compaction, context inspector.</li>\n<li>Persistence: every run appends to a SQLite event log; replay rebuilds the session and verifies the hash chain.</li>\n<li>Providers: Styx Router by default, native Anthropic, another OpenAI-compatible endpoint, or an offline mock for demo runs with no key.</li>\n</ul>\n<p class=\"muted\">This panel is a summary, not a status claim. Run <code>styx --help</code> in the terminal for what this install actually has.</p>\n<p><button id=\"terminal\">Open Terminal (styx repl)</button></p>\n</div>\n<script nonce=\"NONCE\">\n(function () {\n    var vscode = acquireVsCodeApi();\n    document.getElementById('terminal').addEventListener('click', function () { vscode.postMessage({ command: 'terminal' }); });\n})();\n</script>\n</body>\n</html>";

function activate(context) {
    context.subscriptions.push(
        vscode.window.registerWebviewViewProvider(VIEW_TYPE, new HarnessViewProvider()),
        vscode.commands.registerCommand(COMMAND_TERMINAL, () => openTerminal()),
        vscode.commands.registerCommand(COMMAND_ABOUT, () => showAbout())
    );
}

function deactivate() {}

module.exports = { activate, deactivate };
