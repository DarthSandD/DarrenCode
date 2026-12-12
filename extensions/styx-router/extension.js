'use strict';

const vscode = require('vscode');
const http = require('http');
const crypto = require('crypto');

// Styx Router is the local model gateway DarrenCode hosts on this phone.
// The server bundle ships at usr/share/9router and starts with the editor;
// this extension only surfaces it: status, dashboard, and a terminal hint.
// It never starts or stops the server itself.
const DEFAULT_HOST = '127.0.0.1';
const DEFAULT_PORT = 20128;
const PROBE_TIMEOUT_MS = 4000;
const REFRESH_INTERVAL_MS = 30000;
const VIEW_TYPE = 'styxRouter.status';
const COMMAND_OPEN = 'darrencode.styxRouter.openDashboard';
const COMMAND_REFRESH = 'darrencode.styxRouter.refresh';
const COMMAND_TERMINAL = 'darrencode.styxRouter.openTerminal';

// Loopback only, same rule as the StyxRoom extension: a setting can never
// point this panel at a remote host.
function resolveLoopbackHost(value) {
    if (value === '127.0.0.1' || value === 'localhost') { return '127.0.0.1'; }
    if (value === '::1' || value === '[::1]') { return '[::1]'; }
    return DEFAULT_HOST;
}

function resolvePort(value) {
    const port = Number(value);
    return Number.isInteger(port) && port >= 1 && port <= 65535 ? port : DEFAULT_PORT;
}

function routerAddress() {
    const config = vscode.workspace.getConfiguration('styxRouter');
    return {
        host: resolveLoopbackHost(config.get('host')),
        port: resolvePort(config.get('port')),
    };
}

function routerUrl() {
    const address = routerAddress();
    return 'http://' + address.host + ':' + address.port + '/';
}

// One health probe. Any HTTP answer proves a server is listening, even a
// 404 from a route this build does not have; only a connect failure, an
// error, or a timeout counts as down. Tries /health first, then the root.
function probePath(path) {
    const address = routerAddress();
    const host = address.host === '[::1]' ? '::1' : address.host;
    return new Promise((resolve) => {
        let settled = false;
        const done = (result) => { if (!settled) { settled = true; resolve(result); } };
        const request = http.get({ host, port: address.port, path, timeout: PROBE_TIMEOUT_MS }, (response) => {
            response.resume();
            response.on('end', () => done({ answered: true, statusCode: response.statusCode }));
            response.on('error', () => done({ answered: true, statusCode: response.statusCode }));
        });
        request.once('timeout', () => { request.destroy(); done({ answered: false }); });
        request.once('error', () => done({ answered: false }));
    });
}

async function probeRouter() {
    const health = await probePath('/health');
    if (health.answered) {
        return { running: true, detail: vscode.l10n.t('Health check answered {0}', health.statusCode) };
    }
    const root = await probePath('/');
    if (root.answered) {
        return { running: true, detail: vscode.l10n.t('Dashboard answered {0}', root.statusCode) };
    }
    return { running: false };
}

function openTerminal() {
    const terminal = vscode.window.createTerminal({ name: 'Styx Router' });
    terminal.show();
    terminal.sendText(
        'echo "Styx Router dashboard: ' + routerUrl() + '"; ' +
        'if command -v styxrouter >/dev/null 2>&1; then styxrouter --help; ' +
        'else echo "styxrouter CLI is not on PATH in this shell. The dashboard above is the control surface; the server itself is started by DarrenCode."; fi'
    );
}

class RouterViewProvider {
    constructor() {
        this.view = undefined;
        this.timer = undefined;
    }

    resolveWebviewView(view) {
        this.view = view;
        view.webview.options = { enableScripts: true };
        view.webview.html = this.html();
        view.webview.onDidReceiveMessage((message) => {
            if (message.command === 'open') {
                vscode.env.openExternal(vscode.Uri.parse(routerUrl()));
            } else if (message.command === 'refresh') {
                this.refresh();
            } else if (message.command === 'terminal') {
                openTerminal();
            }
        });
        view.onDidChangeVisibility(() => {
            if (view.visible) { this.refresh(); this.startTimer(); } else { this.stopTimer(); }
        });
        view.onDidDispose(() => { this.stopTimer(); this.view = undefined; });
        this.refresh();
        this.startTimer();
    }

    startTimer() {
        this.stopTimer();
        this.timer = setInterval(() => this.refresh(), REFRESH_INTERVAL_MS);
    }

    stopTimer() {
        if (this.timer) { clearInterval(this.timer); this.timer = undefined; }
    }

    async refresh() {
        if (!this.view) { return; }
        const status = await probeRouter();
        if (!this.view) { return; }
        this.view.webview.postMessage({
            command: 'status',
            running: status.running,
            detail: status.detail,
            url: routerUrl(),
        });
    }

    html() {
        const nonce = crypto.randomBytes(16).toString('base64');
        return HTML_TEMPLATE.split('NONCE').join(nonce);
    }
}

const HTML_TEMPLATE = "<!DOCTYPE html>\n<html lang=\"en\">\n<head>\n<meta charset=\"UTF-8\">\n<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; style-src 'unsafe-inline'; script-src 'nonce-NONCE';\">\n<meta name=\"viewport\" content=\"width=device-width, initial-scale=1.0\">\n<style>\nbody { font-family: var(--vscode-font-family); font-size: var(--vscode-font-size); color: var(--vscode-foreground); background: #0B1226; padding: 14px; margin: 0; }\n.card { border: 1px solid #22304f; border-left: 3px solid #5EE7FF; border-radius: 8px; padding: 12px; background: rgba(94,231,255,0.04); }\nh2 { font-size: 14px; margin: 0 0 4px 0; color: #5EE7FF; }\nh3 { font-size: 12px; margin: 14px 0 6px 0; color: #A78BFA; text-transform: uppercase; letter-spacing: 0.06em; }\np, li { line-height: 1.55; }\np { margin: 0 0 10px 0; }\nul { margin: 0 0 10px 0; padding-left: 18px; }\nbutton { background: #123a4d; color: #5EE7FF; border: 1px solid #5EE7FF; border-radius: 6px; padding: 6px 12px; margin: 0 8px 8px 0; cursor: pointer; font: inherit; }\nbutton:hover { background: #174a61; }\nbutton.secondary { background: transparent; color: #A78BFA; border-color: #A78BFA; }\nbutton:disabled { opacity: 0.45; cursor: default; }\n.muted { color: var(--vscode-descriptionForeground); }\n.ok { color: #5EE7FF; font-weight: 600; }\n.down { color: #A78BFA; font-weight: 600; }\ncode { color: #5EE7FF; }\n</style>\n</head>\n<body>\n<div class=\"card\">\n<h2>Styx Router</h2>\n<p class=\"muted\">Local model gateway this phone hosts. One endpoint for Claude Code, the Styx harness, and your other tools.</p>\n<p><span id=\"status\">Checking the router...</span></p>\n<p id=\"detail\" class=\"muted\"></p>\n<p>\n<button id=\"open\" disabled>Open Dashboard</button>\n<button id=\"refresh\" class=\"secondary\">Recheck Status</button>\n<button id=\"terminal\" class=\"secondary\">Open Terminal</button>\n</p>\n<p id=\"note\" class=\"muted\"></p>\n</div>\n<script nonce=\"NONCE\">\n(function () {\n    var vscode = acquireVsCodeApi();\n    var statusEl = document.getElementById('status');\n    var detailEl = document.getElementById('detail');\n    var noteEl = document.getElementById('note');\n    var openEl = document.getElementById('open');\n    document.getElementById('open').addEventListener('click', function () { vscode.postMessage({ command: 'open' }); });\n    document.getElementById('refresh').addEventListener('click', function () {\n        statusEl.textContent = 'Checking the router...';\n        statusEl.className = '';\n        openEl.disabled = true;\n        vscode.postMessage({ command: 'refresh' });\n    });\n    document.getElementById('terminal').addEventListener('click', function () { vscode.postMessage({ command: 'terminal' }); });\n    window.addEventListener('message', function (event) {\n        var m = event.data;\n        if (m.command !== 'status') { return; }\n        if (m.running) {\n            statusEl.textContent = 'Styx Router is running';\n            statusEl.className = 'ok';\n            detailEl.textContent = 'Dashboard at ' + m.url + (m.detail ? ' (' + m.detail + ')' : '');\n            noteEl.textContent = 'Point a tool at this address and it routes through the providers you configured in the dashboard.';\n            openEl.disabled = false;\n        } else {\n            statusEl.textContent = 'Styx Router is not answering';\n            statusEl.className = 'down';\n            detailEl.textContent = 'Nothing answered at ' + m.url;\n            noteEl.textContent = 'The router starts with the editor. If it stays down, this build may have no router bundle, or the server log names the failure. Recheck in a moment.';\n            openEl.disabled = true;\n        }\n    });\n})();\n</script>\n</body>\n</html>";

function activate(context) {
    const provider = new RouterViewProvider();
    context.subscriptions.push(
        vscode.window.registerWebviewViewProvider(VIEW_TYPE, provider),
        vscode.commands.registerCommand(COMMAND_OPEN, async () => {
            await vscode.env.openExternal(vscode.Uri.parse(routerUrl()));
        }),
        vscode.commands.registerCommand(COMMAND_REFRESH, () => provider.refresh()),
        vscode.commands.registerCommand(COMMAND_TERMINAL, () => openTerminal())
    );
}

function deactivate() {}

module.exports = { activate, deactivate };
