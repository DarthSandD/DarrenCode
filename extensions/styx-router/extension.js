'use strict';
const vscode = require('vscode');
/* Shared dashboard host: every Styx panel renders the same shell from
   media/dashboard.css and media/dashboard.js, loaded as real webview
   resources with a strict CSP. State is retained while hidden so chat
   and scroll survive tab switches, the way Claude Code keeps its panel. */
const crypto = require('crypto');
function dashboardHtml(context, webview, boot) {
    const media = vscode.Uri.joinPath(context.extensionUri, 'media');
    const css = webview.asWebviewUri(vscode.Uri.joinPath(media, 'dashboard.css'));
    const js = webview.asWebviewUri(vscode.Uri.joinPath(media, 'dashboard.js'));
    const nonce = crypto.randomBytes(16).toString('base64');
    const bootJson = JSON.stringify(boot).replace(/</g, '\\u003c');
    return '<!DOCTYPE html><html lang="en"><head><meta charset="UTF-8">' +
        '<meta http-equiv="Content-Security-Policy" content="default-src \'none\'; ' +
        'style-src ' + webview.cspSource + '; font-src ' + webview.cspSource + '; script-src \'nonce-' + nonce + '\'; img-src ' + webview.cspSource + ' data:;">' +
        '<meta name="viewport" content="width=device-width, initial-scale=1.0, viewport-fit=cover">' +
        '<link rel="stylesheet" href="' + css + '"></head><body><div id="root"></div>' +
        '<script nonce="' + nonce + '">window.__STYX_BOOT__ = ' + bootJson + ';</script>' +
        '<script nonce="' + nonce + '" src="' + js + '"></script></body></html>';
}
function dashboardOptions(context) {
    return {
        enableScripts: true,
        retainContextWhenHidden: true,
        localResourceRoots: [vscode.Uri.joinPath(context.extensionUri, 'media')]
    };
}

const fs = require('fs');
const os = require('os');
const path = require('path');
function readLen(p) { try { return fs.readFileSync(p, 'utf8').length; } catch (e) { return 0; } }
function learningState() {
    const home = os.homedir();
    const memDir = path.join(home, '.styx', 'memory');
    const inbox = [];
    for (const base of [path.join(home, '.styx'), path.join(home, 'data')]) {
        try {
            const lines = fs.readFileSync(path.join(base, 'memory_inbox.jsonl'), 'utf8').split('\n').filter(Boolean);
            for (const line of lines.slice(-20)) {
                try {
                    const item = JSON.parse(line);
                    if (item.status && item.status !== 'pending') { continue; }
                    inbox.push({ kind: item.kind || 'memory', source: item.source || 'session',
                                 heading: item.title || item.text || 'Proposed learning',
                                 body: item.body || item.reason || '' });
                } catch (e) { /* one bad line never hides the rest */ }
            }
        } catch (e) { /* no inbox yet is a state, not an error */ }
    }
    return {
        memoryUsed: readLen(path.join(memDir, 'MEMORY.md')), memoryCap: 2200,
        userUsed: readLen(path.join(memDir, 'USER.md')), userCap: 1375,
        inbox, journey: []
    };
}
function probeHttp(host, port, paths) {
    const http = require('http');
    const attempt = (p) => new Promise((resolve) => {
        let settled = false;
        const done = (v) => { if (!settled) { settled = true; resolve(v); } };
        const req = http.get({ host, port, path: p, timeout: 3500 }, (res) => {
            let body = '';
            res.on('data', (c) => { if (body.length < 262144) { body += c; } });
            res.on('end', () => done({ answered: true, statusCode: res.statusCode, body }));
            res.on('error', () => done({ answered: true, statusCode: res.statusCode, body }));
        });
        req.once('timeout', () => { req.destroy(); done({ answered: false }); });
        req.once('error', () => done({ answered: false }));
    });
    return (async () => {
        for (const p of paths) {
            const r = await attempt(p);
            if (r.answered) { return r; }
        }
        return { answered: false };
    })();
}


const https = require('https');
function parseVersion(v) { const m = String(v || '').match(/(\d+)\.(\d+)\.(\d+)/); return m ? m.slice(1).map(Number) : null; }
function compareVersions(a, b) {
    const x = parseVersion(a), y = parseVersion(b);
    if (!x || !y) { return null; }
    for (let i = 0; i < 3; i++) { if (x[i] !== y[i]) { return x[i] < y[i] ? -1 : 1; } }
    return 0;
}
function updateCommand(pkg) { return 'npm install -g --prefix "$HOME/.local" ' + pkg + '@latest'; }
function latestNpmVersion(context, pkg) {
    const key = 'styxLatest:' + pkg;
    const cached = context.globalState.get(key);
    if (cached && Date.now() - cached.at < 6 * 3600000) { return Promise.resolve(cached.version); }
    return new Promise((resolve) => {
        const req = https.get('https://registry.npmjs.org/' + pkg + '/latest', { timeout: 3500 }, (res) => {
            let body = '';
            res.on('data', (c) => { if (body.length < 65536) { body += c; } });
            res.on('end', () => {
                let version = null;
                try { version = JSON.parse(body).version || null; } catch (e) { version = null; }
                if (version) { context.globalState.update(key, { version, at: Date.now() }); }
                resolve(version || (cached && cached.version) || null);
            });
        });
        req.once('timeout', () => { req.destroy(); resolve((cached && cached.version) || null); });
        req.once('error', () => resolve((cached && cached.version) || null));
    });
}
function runtimeStatus(installed, latest) {
    if (!installed) { return 'missing'; }
    if (!latest) { return 'unknown-latest'; }
    const c = compareVersions(installed, latest);
    return c === null ? 'unknown' : (c < 0 ? 'stale' : 'latest');
}

const VIEW_TYPE = 'styxRouter.panel';
function resolveLoopbackHost(value) {
    if (value === '127.0.0.1' || value === 'localhost') { return '127.0.0.1'; }
    if (value === '::1' || value === '[::1]') { return '[::1]'; }
    return '127.0.0.1';
}
function routerAddress() {
    const config = vscode.workspace.getConfiguration('styxRouter');
    const port = Number(config.get('port'));
    return { host: resolveLoopbackHost(config.get('host')),
             port: Number.isInteger(port) && port >= 1 && port <= 65535 ? port : 20128 };
}
let lastTest = '';
let runtime = { installed: null, latest: null, status: 'checking', updating: false, error: '' };
let runtimeContext = null;
async function routerState() {
    const { host, port } = routerAddress();
    const url = 'http://' + host + ':' + port + '/';
    const health = await probeHttp(host === '[::1]' ? '::1' : host, port, ['/health', '/']);
    const versionProbe = health.answered ? await probeHttp(host === '[::1]' ? '::1' : host, port, ['/api/version']) : { answered: false };
    try { const v = JSON.parse(versionProbe.body || '{}'); runtime.installed = v.version || v.current || runtime.installed; } catch (e) { /* older router */ }
    if (runtimeContext) { runtime.latest = await latestNpmVersion(runtimeContext, 'styx-router'); }
    runtime.status = runtimeStatus(runtime.installed, runtime.latest);
    let models = [];
    if (health.answered) {
        const list = await probeHttp(host === '[::1]' ? '::1' : host, port, ['/v1/models']);
        try {
            const parsed = JSON.parse(list.body || '{}');
            const rows = parsed.data || parsed.models || [];
            models = rows.map((m) => typeof m === 'string' ? { id: m } :
                { id: m.id || m.name || 'model', provider: m.owned_by || m.provider || '' });
        } catch (e) { models = []; }
    }
    return {
        status: health.answered ? { label: 'Gateway live', tone: 'ok' } : { label: 'Gateway down', tone: 'down' },
        router: {
            running: health.answered, url, port,
            note: health.answered ? vscode.l10n.t('Health check answered {0}', health.statusCode) : 'no answer',
            models: models.length || null, providers: null,
            modelList: models, testResult: lastTest, runtime
        },
        learning: learningState()
    };
}
class RouterViewProvider {
    constructor(context) { this.context = context; this.view = undefined; this.timer = undefined; }
    resolveWebviewView(view) {
        this.view = view;
        view.webview.options = dashboardOptions(this.context);
        view.webview.html = dashboardHtml(this.context, view.webview, {
            app: 'router', heading: 'Styx Router',
            subtitle: 'Local model gateway for every agent',
            tabs: [{ id: 'main', label: 'Gateway' }, { id: 'learning', label: 'Learning' }],
            state: { status: { label: 'Checking', tone: 'busy' }, router: {}, learning: learningState() }
        });
        view.webview.onDidReceiveMessage(async (m) => {
            if (m.command === 'ready' || m.command === 'refresh') { this.push(); }
            else if (m.command === 'open') {
                const { host, port } = routerAddress();
                vscode.env.openExternal(vscode.Uri.parse('http://' + host + ':' + port + '/'));
            } else if (m.command === 'terminal') {
                const t = vscode.window.createTerminal({ name: 'Styx Router' });
                t.show(); t.sendText('echo "Styx Router dashboard: http://127.0.0.1:' + routerAddress().port + '/"');
            } else if (m.command === 'update-runtime') {
                const t = vscode.window.createTerminal({ name: 'Styx Router update' });
                t.show();
                t.sendText(updateCommand('styx-router') + ' && echo "Installed latest Styx Router. Restart the router to run it; the running router was not killed."');
            } else if (m.command === 'route-test') {
                const started = Date.now();
                const { host, port } = routerAddress();
                const r = await probeHttp(host === '[::1]' ? '::1' : host, port, ['/v1/models']);
                lastTest = r.answered
                    ? 'GET /v1/models answered ' + r.statusCode + ' in ' + (Date.now() - started) + ' ms. Gateway routing layer is live; provider calls happen in the dashboard or your tools.'
                    : 'No answer from the gateway. Route test cannot run until it is up.';
                this.push();
            }
        });
        view.onDidChangeVisibility(() => {
            if (view.visible) { this.push(); this.startTimer(); } else { this.stopTimer(); }
        });
        view.onDidDispose(() => { this.view = undefined; this.stopTimer(); });
        this.push(); this.startTimer();
    }
    startTimer() { this.stopTimer(); this.timer = setInterval(() => this.push(), 30000); }
    stopTimer() { if (this.timer) { clearInterval(this.timer); this.timer = undefined; } }
    async push() {
        if (!this.view) { return; }
        const s = await routerState();
        if (this.view) { this.view.webview.postMessage({ command: 'state', state: s }); }
    }
}
function activate(context) {
    runtimeContext = context;
    const provider = new RouterViewProvider(context);
    context.subscriptions.push(
        vscode.window.registerWebviewViewProvider(VIEW_TYPE, provider,
            { webviewOptions: { retainContextWhenHidden: true } }),
        vscode.commands.registerCommand('darrencode.styxRouter.openDashboard', () =>
            vscode.commands.executeCommand('styxRouter.panel.focus')),
        vscode.commands.registerCommand('darrencode.styxRouter.refresh', () => provider.push()),
        vscode.commands.registerCommand('darrencode.styxRouter.openTerminal', () => {
            const t = vscode.window.createTerminal({ name: 'Styx Router' });
            t.show(); t.sendText('echo "Styx Router: http://127.0.0.1:' + routerAddress().port + '/"');
        })
    );
}
function deactivate() {}
module.exports = { activate, deactivate, _test: { compareVersions, runtimeStatus, updateCommand } };
