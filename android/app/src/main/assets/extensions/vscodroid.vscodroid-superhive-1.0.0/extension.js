'use strict';

const vscode = require('vscode');
const net = require('net');
const http = require('http');
const crypto = require('crypto');

// The Hive Server this phone hosts, started by android/app/src/main/assets/
// server.js on first run: `cli start --port 8787 --host 127.0.0.1 --no-open`.
// 8787 is SuperHive 0.8.0's own default port, and 127.0.0.1 is the address the
// launcher binds, so these defaults match the server without configuration.
const DEFAULT_HOST = '127.0.0.1';
const DEFAULT_PORT = 8787;

// How long one status probe attempt waits before the server counts as not
// answering. server.js gives its own port probe 1500 ms, but a slow Hive
// Server can take longer than that to answer /health while still being up,
// so one attempt waits 5000 ms here.
const PROBE_TIMEOUT_MS = 5000;

// How many times the probe tries before reporting the server as down, and
// the pause between tries. A single slow or stalled attempt must not report
// a live server as down: only after every attempt fails is it down.
const PROBE_ATTEMPTS = 2;
const PROBE_RETRY_DELAY_MS = 500;

// How often the room view re-checks the server while it is visible.
const REFRESH_INTERVAL_MS = 30000;

const VIEW_TYPE = 'superhive.room';
const COMMAND_OPEN = 'superhive.open';
const COMMAND_REFRESH = 'superhive.refresh';

/**
 * The loopback address the room is opened at, from settings.
 *
 * Only a loopback address is ever accepted: 127.0.0.1, localhost, or ::1.
 * Anything else falls back to 127.0.0.1, so a setting can never point this
 * extension at a remote host. The room is the one this phone hosts.
 */
function resolveLoopbackHost(value) {
    if (value === '127.0.0.1' || value === 'localhost') {
        return '127.0.0.1';
    }
    if (value === '::1' || value === '[::1]') {
        return '[::1]';
    }
    return '127.0.0.1';
}

function resolvePort(value) {
    const port = Number(value);
    if (Number.isInteger(port) && port >= 1 && port <= 65535) {
        return port;
    }
    return DEFAULT_PORT;
}

function roomAddress() {
    const config = vscode.workspace.getConfiguration('superhive');
    return {
        host: resolveLoopbackHost(config.get('host')),
        port: resolvePort(config.get('port')),
    };
}

function roomUrl() {
    const address = roomAddress();
    return `http://${address.host}:${address.port}/`;
}

/**
 * Asks the Hive Server whether it is up, by the same route its own CLI uses.
 *
 * A TCP connect first, then GET /health, which the server answers with
 * {"status": "ok", ...} once its services have started and 503 while they are
 * still starting. Any HTTP answer, 200 or 503, proves the server is there
 * and ends the probe at once. Only a connect failure, an error, or a
 * timeout is retried, up to PROBE_ATTEMPTS times with a short pause
 * between tries, so a slow but live server is not reported as down on
 * one stalled attempt. The server starts on editor launch, so a miss
 * after every attempt is usually a start still in progress or a build
 * without the bundle, and the view says so rather than opening a dead page.
 */
function probeOnce() {
    const address = roomAddress();
    const hostForSocket = address.host === '[::1]' ? '::1' : address.host;
    return new Promise((resolve) => {
        let settled = false;
        const done = (result) => {
            if (!settled) {
                settled = true;
                resolve(result);
            }
        };
        const socket = net.connect({ host: hostForSocket, port: address.port });
        socket.setTimeout(PROBE_TIMEOUT_MS);
        socket.once('connect', () => {
            const request = http.get(
                {
                    host: hostForSocket,
                    port: address.port,
                    path: '/health',
                    timeout: PROBE_TIMEOUT_MS,
                },
                (response) => {
                    let body = '';
                    response.on('data', (chunk) => { body += chunk; });
                    response.on('end', () => {
                        socket.destroy();
                        let version;
                        try {
                            version = JSON.parse(body).version;
                        } catch (e) { /* a health body that is not JSON yet */ }
                        done({
                            running: response.statusCode === 200,
                            starting: response.statusCode === 503,
                            version: typeof version === 'string' ? version : undefined,
                        });
                    });
                }
            );
            request.once('timeout', () => {
                request.destroy();
                socket.destroy();
                done({ running: false, starting: false });
            });
            request.once('error', () => {
                socket.destroy();
                done({ running: false, starting: false });
            });
        });
        socket.once('timeout', () => {
            socket.destroy();
            done({ running: false, starting: false });
        });
        socket.once('error', () => {
            done({ running: false, starting: false });
        });
    });
}

/**
 * Probes the server, retrying a failed attempt before reporting it down.
 *
 * Any HTTP answer ends the probe at once, since it proves the server is
 * there. A failed attempt waits PROBE_RETRY_DELAY_MS, then tries again,
 * until PROBE_ATTEMPTS attempts are used up. Only then is the server
 * reported as down. The probe stays loopback only: probeOnce connects
 * to the address roomAddress() resolved, which is always 127.0.0.1 or ::1.
 */
async function probeServer() {
    let result = { running: false, starting: false };
    for (let attempt = 1; attempt <= PROBE_ATTEMPTS; attempt++) {
        result = await probeOnce();
        if (result.running || result.starting || attempt === PROBE_ATTEMPTS) {
            return result;
        }
        await new Promise((resolve) => setTimeout(resolve, PROBE_RETRY_DELAY_MS));
    }
    return result;
}

/**
 * The room view: status and an Open button, and nothing else.
 *
 * This view deliberately does not frame the web UI. The Hive Server answers
 * every HTML response with `frame-ancestors 'none'` (measured in superhive
 * 0.8.0, dist/server/index.js), so a browser refuses to show it inside any
 * iframe, including a VS Code webview. The room opens in the browser instead,
 * where it runs as its own page, and this view is the place that checks the
 * server is there first and says plainly when it is not.
 */
class RoomViewProvider {
    constructor(context) {
        this.context = context;
        this.view = undefined;
        this.timer = undefined;
    }

    resolveWebviewView(webviewView) {
        this.view = webviewView;
        webviewView.webview.options = { enableScripts: true };
        webviewView.onDidDispose(() => {
            this.view = undefined;
            this.stopRefreshing();
        });
        webviewView.onDidChangeVisibility(() => {
            if (webviewView.visible) {
                this.refresh();
                this.startRefreshing();
            } else {
                this.stopRefreshing();
            }
        });
        webviewView.webview.onDidReceiveMessage((message) => {
            if (message.command === 'open') {
                vscode.commands.executeCommand(COMMAND_OPEN);
            } else if (message.command === 'refresh') {
                this.refresh();
            }
        });
        webviewView.webview.html = this.html(webviewView.webview);
        if (webviewView.visible) {
            this.refresh();
            this.startRefreshing();
        }
    }

    startRefreshing() {
        this.stopRefreshing();
        this.timer = setInterval(() => this.refresh(), REFRESH_INTERVAL_MS);
    }

    stopRefreshing() {
        if (this.timer !== undefined) {
            clearInterval(this.timer);
            this.timer = undefined;
        }
    }

    async refresh() {
        if (!this.view) {
            return;
        }
        const status = await probeServer();
        // The view can be disposed while the probe is in flight; posting
        // to a disposed webview throws, so check again after the await.
        if (!this.view) {
            return;
        }
        this.view.webview.postMessage({
            command: 'status',
            running: status.running,
            starting: status.starting,
            version: status.version,
            url: roomUrl(),
        });
    }

    html(webview) {
        // A CSP nonce must be unpredictable: Date.now plus Math.random is
        // guessable, so the nonce comes from the crypto module instead.
        const nonce = crypto.randomBytes(16).toString('base64');
        return `<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; script-src 'nonce-${nonce}';">
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<style>
body { font-family: var(--vscode-font-family); font-size: var(--vscode-font-size); color: var(--vscode-foreground); padding: 12px; margin: 0; }
h2 { font-size: 13px; margin: 0 0 8px 0; }
p { margin: 0 0 12px 0; line-height: 1.5; }
button { background: var(--vscode-button-background); color: var(--vscode-button-foreground); border: none; padding: 6px 14px; margin: 0 8px 8px 0; cursor: pointer; font: inherit; }
button:hover { background: var(--vscode-button-hoverBackground); }
button.secondary { background: var(--vscode-button-secondaryBackground); color: var(--vscode-button-secondaryForeground); }
button.secondary:hover { background: var(--vscode-button-secondaryHoverBackground); }
button:disabled { opacity: 0.5; cursor: default; }
#status { font-weight: 600; }
.muted { color: var(--vscode-descriptionForeground); }
</style>
</head>
<body>
<h2>SuperHive Room</h2>
<p><span id="status">Checking the Hive Server&hellip;</span></p>
<p id="detail" class="muted"></p>
<p>
<button id="open" disabled>Open Room</button>
<button id="refresh" class="secondary">Recheck</button>
</p>
<p id="note" class="muted"></p>
<script nonce="${nonce}">
(function () {
    var vscode = acquireVsCodeApi();
    var statusEl = document.getElementById('status');
    var detailEl = document.getElementById('detail');
    var openEl = document.getElementById('open');
    var refreshEl = document.getElementById('refresh');
    var noteEl = document.getElementById('note');
    openEl.addEventListener('click', function () {
        vscode.postMessage({ command: 'open' });
    });
    refreshEl.addEventListener('click', function () {
        statusEl.textContent = 'Checking the Hive Server\u2026';
        openEl.disabled = true;
        vscode.postMessage({ command: 'refresh' });
    });
    window.addEventListener('message', function (event) {
        var message = event.data;
        if (message.command !== 'status') { return; }
        if (message.running) {
            statusEl.textContent = 'Hive Server is running';
            detailEl.textContent = (message.version ? 'SuperHive ' + message.version + ' at ' : 'Room at ') + message.url;
            noteEl.textContent = 'The room opens in the browser. Agents started from the terminal and from the room share one database, so what you see there is the same room the CLIs joined.';
            openEl.disabled = false;
        } else if (message.starting) {
            statusEl.textContent = 'Hive Server is starting';
            detailEl.textContent = 'Room at ' + message.url;
            noteEl.textContent = 'Wait a moment and press Recheck.';
            openEl.disabled = true;
        } else {
            statusEl.textContent = 'Hive Server is not running';
            detailEl.textContent = 'Nothing answers at ' + message.url;
            noteEl.textContent = 'The server starts with the editor. If it stays down, the install has no SuperHive bundle, or the server log at ~/.superhive/launcher.log names the failure.';
            openEl.disabled = true;
        }
    });
})();
</script>
</body>
</html>`;
    }
}

function activate(context) {
    const provider = new RoomViewProvider(context);
    context.subscriptions.push(
        vscode.window.registerWebviewViewProvider(VIEW_TYPE, provider),
        vscode.commands.registerCommand(COMMAND_OPEN, async () => {
            // Loopback opens without the external-link prompt: server.js leaves
            // 127.0.0.1 out of its trusted-domain list for exactly that reason,
            // the workbench matcher answers loopback before consulting the list.
            await vscode.env.openExternal(vscode.Uri.parse(roomUrl()));
        }),
        vscode.commands.registerCommand(COMMAND_REFRESH, () => provider.refresh())
    );
}

function deactivate() {}

module.exports = { activate, deactivate };
