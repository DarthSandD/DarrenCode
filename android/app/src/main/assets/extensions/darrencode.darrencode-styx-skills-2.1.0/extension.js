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

const VIEW_TYPE = 'styxSkills.library';
function parseSkill(dir, name, scope) {
    const file = path.join(dir, name, 'SKILL.md');
    let text = '';
    try { text = fs.readFileSync(file, 'utf8'); } catch (e) { return { name, scope, path: file, state: 'error', error: 'SKILL.md missing or unreadable', description: '', preview: '' }; }
    const fm = text.match(/^---\n([\s\S]*?)\n---/);
    const field = (key) => {
        if (!fm) { return ''; }
        const m = fm[1].match(new RegExp('^' + key + ':\\s*(.+)$', 'm'));
        return m ? m[1].trim().replace(/^["']|["']$/g, '') : '';
    };
    let mtime = 0;
    try { mtime = fs.statSync(file).mtimeMs; } catch (e) { /* state stays active */ }
    const ageDays = (Date.now() - mtime) / 86400000;
    return {
        name: field('name') || name,
        description: field('description'),
        category: field('category'),
        scope, path: file,
        state: ageDays > 30 ? 'archived' : (ageDays > 14 ? 'stale' : 'active'),
        lastUsed: mtime ? new Date(mtime).toISOString().slice(0, 10) : '',
        preview: text.slice(0, 900)
    };
}
function installedSkills() {
    const out = [];
    const rootsSeen = [];
    const roots = [[path.join(os.homedir(), '.claude', 'skills'), 'personal'],
                   [path.join(os.homedir(), '.styx', 'skills'), 'styx']];
    for (const folder of vscode.workspace.workspaceFolders || []) {
        roots.push([path.join(folder.uri.fsPath, '.claude', 'skills'), 'workspace']);
    }
    for (const [dir, scope] of roots) {
        let entries = [];
        try { entries = fs.readdirSync(dir, { withFileTypes: true }); rootsSeen.push({ scope, path: dir, count: 0 }); } catch (e) { rootsSeen.push({ scope, path: dir, count: 0, error: 'not found' }); continue; }
        for (const entry of entries) {
            if (!entry.isDirectory()) { continue; }
            const skill = parseSkill(dir, entry.name, scope);
            if (skill) { out.push(skill); rootsSeen[rootsSeen.length - 1].count++; }
        }
    }
    out.roots = rootsSeen;
    return out.sort((a, b) => a.name.localeCompare(b.name));
}
function state() {
    const skills = installedSkills();
    return {
        status: { label: skills.length + ' installed', tone: skills.length ? 'ok' : 'busy' },
        skills, skillRoots: skills.roots || [], loadErrors: skills.filter((x) => x.state === 'error'), selectedSkill: null, learning: learningState()
    };
}
class SkillsViewProvider {
    constructor(context) { this.context = context; this.view = undefined; }
    resolveWebviewView(view) {
        this.view = view;
        view.webview.options = dashboardOptions(this.context);
        view.webview.html = dashboardHtml(this.context, view.webview, {
            app: 'skills', heading: 'Styx Skills',
            subtitle: 'Skill library with curator state',
            tabs: [{ id: 'library', label: 'Library' }, { id: 'learning', label: 'Learning' }],
            state: state()
        });
        view.webview.onDidReceiveMessage((m) => {
            if (m.command === 'ready' || m.command === 'refresh') { this.push(); }
            else if (m.command === 'terminal') {
                const t = vscode.window.createTerminal({ name: 'Styx Skills' });
                t.show(); t.sendText('ls -1 ~/.claude/skills 2>/dev/null || echo "No ~/.claude/skills directory yet."');
            } else if (m.command === 'skill-open-file') {
                const skill = installedSkills()[Number(m.index || 0)];
                if (skill) {
                    vscode.workspace.openTextDocument(skill.path).then((doc) =>
                        vscode.window.showTextDocument(doc));
                }
            }
        });
        view.onDidChangeVisibility(() => { if (view.visible) { this.push(); } });
        view.onDidDispose(() => { this.view = undefined; });
    }
    push() { if (this.view) { this.view.webview.postMessage({ command: 'state', state: state() }); } }
}
function activate(context) {
    const provider = new SkillsViewProvider(context);
    context.subscriptions.push(
        vscode.window.registerWebviewViewProvider(VIEW_TYPE, provider,
            { webviewOptions: { retainContextWhenHidden: true } }),
        vscode.commands.registerCommand('darrencode.styxSkills.openLibrary', () =>
            vscode.commands.executeCommand('styxSkills.library.focus')),
        vscode.commands.registerCommand('darrencode.styxSkills.refresh', () => provider.push())
    );
}
function deactivate() {}
module.exports = { activate, deactivate, _test: { parseSkill, installedSkills } };
