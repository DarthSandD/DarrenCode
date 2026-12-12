'use strict';

const vscode = require('vscode');
const crypto = require('crypto');
const fs = require('fs');
const os = require('os');
const path = require('path');

// Styx Skills: a small picker-info panel. It lists SKILL.md folders the
// agents on this phone can load, from the personal skills directory and
// from the open workspace. It reads directory names only; skill bodies
// load in the agent, on invocation, not here.
const VIEW_TYPE = 'styxSkills.picker';
const COMMAND_OPEN = 'darrencode.styxSkills.openPicker';
const COMMAND_REFRESH = 'darrencode.styxSkills.refresh';

function skillsIn(dir, label) {
    let entries;
    try {
        entries = fs.readdirSync(dir, { withFileTypes: true });
    } catch (e) {
        return [];
    }
    return entries
        .filter((entry) => entry.isDirectory())
        .filter((entry) => fs.existsSync(path.join(dir, entry.name, 'SKILL.md')))
        .map((entry) => entry.name + ' (' + label + ')')
        .sort();
}

function installedSkills() {
    const found = skillsIn(path.join(os.homedir(), '.claude', 'skills'), 'personal');
    const folders = vscode.workspace.workspaceFolders || [];
    for (const folder of folders) {
        found.push(...skillsIn(path.join(folder.uri.fsPath, '.claude', 'skills'), 'workspace'));
    }
    return found;
}

class SkillsViewProvider {
    constructor() { this.view = undefined; }

    resolveWebviewView(view) {
        this.view = view;
        view.webview.options = { enableScripts: true };
        const nonce = crypto.randomBytes(16).toString('base64');
        view.webview.html = VIEW_HTML.split('NONCE').join(nonce);
        view.webview.onDidReceiveMessage((message) => {
            if (message.command === 'refresh') { this.refresh(); }
            if (message.command === 'terminal') {
                const terminal = vscode.window.createTerminal({ name: 'Styx Skills' });
                terminal.show();
                terminal.sendText('ls -1 ~/.claude/skills 2>/dev/null || echo "No ~/.claude/skills directory yet."');
            }
        });
        view.onDidChangeVisibility(() => { if (view.visible) { this.refresh(); } });
        view.onDidDispose(() => { this.view = undefined; });
        this.refresh();
    }

    refresh() {
        if (!this.view) { return; }
        this.view.webview.postMessage({ command: 'skills', skills: installedSkills() });
    }
}

const VIEW_HTML = "<!DOCTYPE html>\n<html lang=\"en\">\n<head>\n<meta charset=\"UTF-8\">\n<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; style-src 'unsafe-inline'; script-src 'nonce-NONCE';\">\n<meta name=\"viewport\" content=\"width=device-width, initial-scale=1.0\">\n<style>\nbody { font-family: var(--vscode-font-family); font-size: var(--vscode-font-size); color: var(--vscode-foreground); background: #0B1226; padding: 14px; margin: 0; }\n.card { border: 1px solid #22304f; border-left: 3px solid #5EE7FF; border-radius: 8px; padding: 12px; background: rgba(94,231,255,0.04); }\nh2 { font-size: 14px; margin: 0 0 4px 0; color: #5EE7FF; }\nh3 { font-size: 12px; margin: 14px 0 6px 0; color: #A78BFA; text-transform: uppercase; letter-spacing: 0.06em; }\np, li { line-height: 1.55; }\np { margin: 0 0 10px 0; }\nul { margin: 0 0 10px 0; padding-left: 18px; }\nbutton { background: #123a4d; color: #5EE7FF; border: 1px solid #5EE7FF; border-radius: 6px; padding: 6px 12px; margin: 0 8px 8px 0; cursor: pointer; font: inherit; }\nbutton:hover { background: #174a61; }\nbutton.secondary { background: transparent; color: #A78BFA; border-color: #A78BFA; }\nbutton:disabled { opacity: 0.45; cursor: default; }\n.muted { color: var(--vscode-descriptionForeground); }\n.ok { color: #5EE7FF; font-weight: 600; }\n.down { color: #A78BFA; font-weight: 600; }\ncode { color: #5EE7FF; }\n</style>\n</head>\n<body>\n<div class=\"card\">\n<h2>Styx Skills</h2>\n<p class=\"muted\">Skills are SKILL.md playbooks your agents load on demand. This panel lists what is installed on this phone.</p>\n<p><span id=\"status\">Looking for installed skills...</span></p>\n<ul id=\"list\"></ul>\n<p>\n<button id=\"refresh\" class=\"secondary\">Recheck</button>\n<button id=\"terminal\" class=\"secondary\">Open Terminal</button>\n</p>\n<p class=\"muted\">Personal skills live in <code>~/.claude/skills</code>. Project skills live in <code>.claude/skills</code> inside the workspace. A skill body loads only when the agent invokes it, so a long list costs almost no context.</p>\n</div>\n<script nonce=\"NONCE\">\n(function () {\n    var vscode = acquireVsCodeApi();\n    var statusEl = document.getElementById('status');\n    var listEl = document.getElementById('list');\n    document.getElementById('refresh').addEventListener('click', function () {\n        statusEl.textContent = 'Looking for installed skills...';\n        vscode.postMessage({ command: 'refresh' });\n    });\n    document.getElementById('terminal').addEventListener('click', function () { vscode.postMessage({ command: 'terminal' }); });\n    window.addEventListener('message', function (event) {\n        var m = event.data;\n        if (m.command !== 'skills') { return; }\n        listEl.innerHTML = '';\n        if (!m.skills || m.skills.length === 0) {\n            statusEl.textContent = 'No skills found yet.';\n            var li = document.createElement('li');\n            li.textContent = 'Add a folder with a SKILL.md under ~/.claude/skills, then press Recheck.';\n            listEl.appendChild(li);\n            return;\n        }\n        statusEl.textContent = m.skills.length + (m.skills.length === 1 ? ' skill installed' : ' skills installed');\n        m.skills.forEach(function (name) {\n            var li = document.createElement('li');\n            li.textContent = name;\n            listEl.appendChild(li);\n        });\n    });\n})();\n</script>\n</body>\n</html>";

function activate(context) {
    const provider = new SkillsViewProvider();
    context.subscriptions.push(
        vscode.window.registerWebviewViewProvider(VIEW_TYPE, provider),
        vscode.commands.registerCommand(COMMAND_OPEN, async () => {
            await vscode.commands.executeCommand('workbench.view.extension.styx-skills');
            provider.refresh();
        }),
        vscode.commands.registerCommand(COMMAND_REFRESH, () => provider.refresh())
    );
}

function deactivate() {}

module.exports = { activate, deactivate };
