'use strict';
const vscode = require('vscode');
const { execFile } = require('child_process');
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

const VIEW_TYPE = 'styxHarness.panel';
let planMode = false;
let stream = [];
function cliPath() {
    const candidates = [path.join(os.homedir(), '.local', 'bin', 'styx'),
                        path.join(os.homedir(), '.styx', 'bin', 'styx')];
    for (const c of candidates) { if (fs.existsSync(c)) { return c; } }
    for (const dir of (process.env.PATH || '').split(':')) {
        const c = path.join(dir, 'styx');
        if (dir && fs.existsSync(c)) { return c; }
    }
    return null;
}
function state() {
    const cli = cliPath();
    return {
        status: cli ? { label: 'Agent ready', tone: 'ok' } : { label: 'CLI not installed', tone: 'down' },
        cliInstalled: Boolean(cli), planMode, stream,
        model: 'router default', provider: 'Styx Router',
        contextUsed: 0, contextCap: 200000, contextPct: 0, cost: null,
        sessions: [], checkpoints: 0, learning: learningState(),
        profiles: [], gateway: {}
    };
}
class HarnessViewProvider {
    constructor(context) { this.context = context; this.view = undefined; }
    resolveWebviewView(view) {
        this.view = view;
        view.webview.options = dashboardOptions(this.context);
        view.webview.html = dashboardHtml(this.context, view.webview, {
            app: 'harness', heading: 'Styx Harness',
            subtitle: 'Coding agent, exact approvals, visible learning',
            tabs: [{ id: 'chat', label: 'Chat' }, { id: 'sessions', label: 'Sessions' },
                   { id: 'learning', label: 'Learning' }, { id: 'profiles', label: 'Profiles' }],
            state: state()
        });
        view.webview.onDidReceiveMessage((m) => this.onMessage(m));
        view.onDidDispose(() => { this.view = undefined; });
    }
    push() { if (this.view) { this.view.webview.postMessage({ command: 'state', state: state() }); } }
    append(item) {
        stream.push(item);
        if (this.view) { this.view.webview.postMessage({ command: 'append', item }); }
    }
    onMessage(m) {
        if (m.command === 'ready' || m.command === 'refresh') { this.push(); }
        else if (m.command === 'terminal') { openTerminal(); }
        else if (m.command === 'prompt') { this.runPrompt(String(m.text || '')); }
        else if (m.command === 'approve' || m.command === 'deny') {
            this.append({ role: 'agent', text: (m.command === 'approve' ? 'Approved exactly that. ' : 'Denied. ') +
                'Approvals bind to one exact command or edit, nothing wider.' });
        } else if (m.command === 'inbox-approve' || m.command === 'inbox-reject') {
            runCli(['memory', m.command === 'inbox-approve' ? 'approve' : 'reject', String(m.index || '')],
                   () => this.push());
        } else if (m.command === 'rewind') { openTerminal('styx checkpoints list'); }
    }
    runPrompt(text) {
        const trimmed = text.trim();
        if (!trimmed) { return; }
        if (trimmed === '/plan') { planMode = true; this.push(); return; }
        if (trimmed === '/build') { planMode = false; this.push(); return; }
        if (trimmed === '/clear') { stream = []; this.push(); return; }
        if (trimmed.startsWith('/')) {
            const tabFor = { '/memory': 'learning', '/inbox': 'learning', '/journey': 'learning',
                             '/context': 'sessions', '/skills': 'learning' };
            const tab = tabFor[trimmed.split(' ')[0]];
            if (tab && this.view) { this.view.webview.postMessage({ command: 'tab', tab }); return; }
            openTerminal('styx ' + trimmed.slice(1));
            return;
        }
        const cli = cliPath();
        if (!cli) {
            this.append({ role: 'agent', text: 'The Styx harness CLI is not installed on this phone yet, so I cannot run that. ' +
                'Install it, reopen this panel, and the same prompt runs for real. No fake reply from me.' });
            return;
        }
        const folders = vscode.workspace.workspaceFolders || [];
        const cwd = folders.length ? folders[0].uri.fsPath : os.homedir();
        this.append({ role: 'tool', tool: 'styx run', summary: planMode ? 'plan mode' : 'exact approvals on' });
        execFile(cli, ['run', '--task', trimmed, '--output-format', 'json'],
                 { cwd, timeout: 600000, maxBuffer: 4194304 }, (err, stdout, stderr) => {
            let text = '';
            try {
                const env = JSON.parse(stdout);
                text = env.answer || env.result || env.summary || JSON.stringify(env).slice(0, 2000);
            } catch (e) { text = (stdout || '').trim().slice(0, 4000); }
            if (!text) {
                text = 'The run ended without an answer' + (err ? ' (' + err.message + ')' : '') +
                       ((stderr || '').trim() ? ': ' + stderr.trim().slice(0, 600) : '.');
            }
            this.append({ role: 'agent', text });
            this.push();
        });
    }
}
function runCli(args, done) {
    const cli = cliPath();
    if (!cli) { vscode.window.showWarningMessage(vscode.l10n.t('Styx harness CLI is not installed yet.')); return; }
    execFile(cli, args, { timeout: 60000 }, () => { if (done) { done(); } });
}
function openTerminal(command) {
    const terminal = vscode.window.createTerminal({ name: 'Styx Harness' });
    terminal.show();
    terminal.sendText(command || (cliPath() ? 'styx repl' :
        'echo "Styx harness CLI (styx) is not on PATH yet. Install it, then run: styx repl"'));
}
function activate(context) {
    const provider = new HarnessViewProvider(context);
    context.subscriptions.push(
        vscode.window.registerWebviewViewProvider(VIEW_TYPE, provider,
            { webviewOptions: { retainContextWhenHidden: true } }),
        vscode.commands.registerCommand('darrencode.styxHarness.openPanel', () =>
            vscode.commands.executeCommand('styxHarness.panel.focus')),
        vscode.commands.registerCommand('darrencode.styxHarness.openTerminal', () => openTerminal()),
        vscode.commands.registerCommand('darrencode.styxHarness.newSession', () => {
            stream = []; provider.push();
            vscode.commands.executeCommand('styxHarness.panel.focus');
        })
    );
}
function deactivate() {}
module.exports = { activate, deactivate };
