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
        'style-src ' + webview.cspSource + '; script-src \'nonce-' + nonce + '\'; img-src ' + webview.cspSource + ' data:;">' +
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
function updateCommand(pkg, version) {
    return 'npm install -g --prefix "$HOME/.local" ' + pkg + '@' + (version || 'latest');
}
/* Live registry lookup. Resolves {version, live}: live is true only when
   the registry itself answered just now. A cached or recorded version is
   shown as a fallback, never passed off as live, and never installed. */
function latestNpmVersion(context, pkg, force) {
    const key = 'styxLatest:' + pkg;
    const cached = context && context.globalState ? context.globalState.get(key) : null;
    if (!force && cached && Date.now() - cached.at < 6 * 3600000) {
        return Promise.resolve({ version: cached.version, live: false });
    }
    return new Promise((resolve) => {
        const req = https.get('https://registry.npmjs.org/' + pkg + '/latest', { timeout: 6000 }, (res) => {
            let body = '';
            res.on('data', (c) => { if (body.length < 65536) { body += c; } });
            res.on('end', () => {
                let version = null;
                try { version = JSON.parse(body).version || null; } catch (e) { version = null; }
                if (version && res.statusCode === 200) {
                    if (context && context.globalState) {
                        context.globalState.update(key, { version, at: Date.now() });
                    }
                    resolve({ version, live: true });
                } else {
                    resolve({ version: (cached && cached.version) || null, live: false });
                }
            });
        });
        req.once('timeout', () => { req.destroy(); resolve({ version: (cached && cached.version) || null, live: false }); });
        req.once('error', () => resolve({ version: (cached && cached.version) || null, live: false }));
    });
}
function runtimeStatus(installed, latest) {
    if (!installed) { return 'missing'; }
    if (!latest) { return 'unknown-latest'; }
    const c = compareVersions(installed, latest);
    return c === null ? 'unknown' : (c < 0 ? 'stale' : 'latest');
}

/* ---------- Claude Code settings (~/.claude/settings.json) ----------
   Changing the model writes exactly two fields: top-level `model` and
   `env.ANTHROPIC_BASE_URL`. Everything else in the file, the auth token
   included, is carried through as parsed and never read for display,
   never logged, never sent anywhere. The write is atomic (temp file in
   the same directory, then rename) and the previous file is kept as
   settings.json.bak. Invalid JSON is never overwritten. */
function claudeSettingsPath(home) {
    return path.join(home || os.homedir(), '.claude', 'settings.json');
}
function readClaudeSettings(home) {
    const file = claudeSettingsPath(home);
    let raw;
    try { raw = fs.readFileSync(file, 'utf8'); }
    catch (e) {
        if (e.code === 'ENOENT') { return { exists: false, valid: true, model: null, baseUrl: null, effortLevel: null, envEffort: null, error: '' }; }
        return { exists: true, valid: false, model: null, baseUrl: null, effortLevel: null, envEffort: null,
                 error: 'settings.json could not be read (' + e.code + '). Nothing was changed.' };
    }
    let parsed;
    try { parsed = JSON.parse(raw); }
    catch (e) {
        return { exists: true, valid: false, model: null, baseUrl: null, effortLevel: null, envEffort: null,
                 error: 'settings.json is not valid JSON, so nothing was overwritten. Fix it, then try again.' };
    }
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
        return { exists: true, valid: false, model: null, baseUrl: null, effortLevel: null, envEffort: null,
                 error: 'settings.json does not hold a settings object, so nothing was overwritten.' };
    }
    const env = (parsed.env && typeof parsed.env === 'object' && !Array.isArray(parsed.env)) ? parsed.env : {};
    return {
        exists: true, valid: true,
        model: typeof parsed.model === 'string' ? parsed.model : null,
        baseUrl: typeof env.ANTHROPIC_BASE_URL === 'string' ? env.ANTHROPIC_BASE_URL : null,
        effortLevel: typeof parsed.effortLevel === 'string' ? parsed.effortLevel : null,
        envEffort: typeof env.CLAUDE_CODE_EFFORT_LEVEL === 'string' ? env.CLAUDE_CODE_EFFORT_LEVEL : null,
        error: ''
    };
}
function validModelId(model) {
    return typeof model === 'string' && model.length > 0 && model.length <= 200 &&
        !/[\s\x00-\x1f\x7f]/.test(model);
}
/* Effort. The repo's settings keys are top-level `effortLevel` and the
   per-model `modelSettings.<model>.effortLevel` (seed settings.json);
   `env.CLAUDE_CODE_EFFORT_LEVEL` is written only for a manual effort.
   Auto (the default) removes the env override, and for a non-Anthropic
   model also removes effortLevel / modelSettings effort, so Claude
   Code sends no Anthropic thinking/effort fields to a provider that
   may hang or reject them (the cmc/deepseek High hang). The effort
   choice itself lives in extension state, not in settings.json. */
const EFFORT_LEVELS = ['auto', 'low', 'medium', 'high', 'xhigh'];
function normalizeEffort(effort) {
    return EFFORT_LEVELS.indexOf(effort) >= 0 ? effort : 'auto';
}
function isAnthropicModel(model) {
    const base = String(model || '').split('/').pop() || '';
    return /^claude-/i.test(base);
}
function effectiveEffort(model, effort) {
    const e = normalizeEffort(effort);
    return e === 'auto' ? null : e;
}
function applyEffortToSettings(parsed, model, effort) {
    if (effort === undefined) { return; }
    const e = normalizeEffort(effort);
    if (!parsed.env || typeof parsed.env !== 'object' || Array.isArray(parsed.env)) { parsed.env = {}; }
    const perModel = (parsed.modelSettings && typeof parsed.modelSettings === 'object' &&
        !Array.isArray(parsed.modelSettings) && parsed.modelSettings[model] &&
        typeof parsed.modelSettings[model] === 'object') ? parsed.modelSettings[model] : null;
    if (e === 'auto') {
        delete parsed.env.CLAUDE_CODE_EFFORT_LEVEL;
        if (!isAnthropicModel(model)) {
            delete parsed.effortLevel;
            if (perModel) { delete perModel.effortLevel; }
        }
    } else {
        parsed.env.CLAUDE_CODE_EFFORT_LEVEL = e;
        parsed.effortLevel = e;
        if (perModel) { perModel.effortLevel = e; }
    }
}
/* Merge-write through one atomic path. Returns {ok, created, error}.
   On any failure the file on disk is exactly what it was before. */
function writeClaudeSettings(home, mutate) {
    const file = claudeSettingsPath(home);
    let parsed = {};
    let created = false;
    let raw = null;
    try { raw = fs.readFileSync(file, 'utf8'); }
    catch (e) {
        if (e.code !== 'ENOENT') {
            return { ok: false, created: false, error: 'settings.json could not be read (' + e.code + '). Nothing was changed.' };
        }
        created = true;
    }
    if (raw !== null) {
        try { parsed = JSON.parse(raw); }
        catch (e) {
            return { ok: false, created: false,
                     error: 'settings.json is not valid JSON, so nothing was overwritten. Fix it, then try again.' };
        }
        if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
            return { ok: false, created: false,
                     error: 'settings.json does not hold a settings object, so nothing was overwritten.' };
        }
    }
    const refusal = mutate(parsed);
    if (refusal) { return { ok: false, created: false, error: refusal }; }
    const text = JSON.stringify(parsed, null, 2) + '\n';
    const dir = path.dirname(file);
    const tmp = path.join(dir, '.settings.json.tmp-' + process.pid + '-' + Date.now());
    try {
        fs.mkdirSync(dir, { recursive: true });
        if (raw !== null) { fs.writeFileSync(file + '.bak', raw); }
        fs.writeFileSync(tmp, text, { mode: 0o600 });
        fs.renameSync(tmp, file);
    } catch (e) {
        try { fs.unlinkSync(tmp); } catch (ignored) { /* temp may not exist */ }
        return { ok: false, created: false,
                 error: 'Writing settings.json failed (' + (e.code || e.message) + '). The old file is untouched; retry is safe.' };
    }
    return { ok: true, created, error: '' };
}
function applyClaudeModel(home, model, baseUrl, opts) {
    if (!validModelId(model)) {
        return { ok: false, created: false, error: 'That model id is empty or has spaces in it. Nothing was written.' };
    }
    return writeClaudeSettings(home, (parsed) => {
        parsed.model = model;
        if (!parsed.env || typeof parsed.env !== 'object' || Array.isArray(parsed.env)) { parsed.env = {}; }
        parsed.env.ANTHROPIC_BASE_URL = baseUrl;
        applyEffortToSettings(parsed, model, opts && opts.effort);
        return null;
    });
}
function applyClaudeEffort(home, model, effort) {
    return writeClaudeSettings(home, (parsed) => {
        applyEffortToSettings(parsed, model, effort);
        return null;
    });
}
/* Toggle-off restore: put back exactly the model / base URL / effort
   keys captured before router sync first overwrote them. A null field
   means the key was absent and is removed again. Token untouched. */
function restoreClaudeSettings(home, backup) {
    if (!backup || typeof backup !== 'object') {
        return { ok: false, created: false, error: 'No previous model was stored, so there is nothing to restore.' };
    }
    return writeClaudeSettings(home, (parsed) => {
        if (backup.model) { parsed.model = backup.model; } else { delete parsed.model; }
        if (!parsed.env || typeof parsed.env !== 'object' || Array.isArray(parsed.env)) { parsed.env = {}; }
        if (backup.baseUrl) { parsed.env.ANTHROPIC_BASE_URL = backup.baseUrl; }
        else { delete parsed.env.ANTHROPIC_BASE_URL; }
        if (backup.effortLevel) { parsed.effortLevel = backup.effortLevel; }
        else { delete parsed.effortLevel; }
        if (backup.envEffort) { parsed.env.CLAUDE_CODE_EFFORT_LEVEL = backup.envEffort; }
        else { delete parsed.env.CLAUDE_CODE_EFFORT_LEVEL; }
        return null;
    });
}
function providerPrefix(model, provider) {
    if (provider) { return String(provider); }
    const parts = String(model || '').split('/');
    return parts.length > 1 && parts[0] ? parts[0] : 'router';
}
/* Grouped picker data: groups by provider prefix, healthy models
   first inside a group, then untested, then broken with its reason.
   Health is the last real-message test result, stored per model. */
function groupModels(models, health, current) {
    const rank = (h) => h === 'healthy' ? 0 : ((h === 'broken' || h === 'stale') ? 2 : 1);
    const groups = new Map();
    for (const m of models || []) {
        const id = typeof m === 'string' ? m : m.id;
        if (!id) { continue; }
        const record = (health && health[id]) || null;
        const status = record ? (record.ok ? 'healthy' : 'broken') : 'untested';
        const group = providerPrefix(id, typeof m === 'string' ? '' : m.provider);
        if (!groups.has(group)) { groups.set(group, []); }
        groups.get(group).push({
            id, provider: (typeof m === 'string' ? '' : m.provider) || '', group,
            health: status, reason: record && !record.ok ? (record.reason || '') : '',
            ms: record && record.ok ? (record.ms || null) : null,
            current: id === current
        });
    }
    if (current && !(models || []).some((m) => (typeof m === 'string' ? m : m.id) === current)) {
        const group = providerPrefix(current);
        if (!groups.has(group)) { groups.set(group, []); }
        groups.get(group).push({
            id: current, provider: '', group, health: 'stale',
            reason: 'stale · not in the router model list any more',
            ms: null, current: true
        });
    }
    const out = [];
    for (const [group, items] of groups) {
        items.sort((a, b) => rank(a.health) - rank(b.health) || a.id.localeCompare(b.id));
        out.push({ group, items, best: Math.min.apply(null, items.map((i) => rank(i.health))) });
    }
    out.sort((a, b) => a.best - b.best || a.group.localeCompare(b.group));
    return out.map((g) => ({ group: g.group, items: g.items }));
}
/* The exact shape Claude Code sends, shrunk to one token: same model,
   same effort fields the Effort setting will produce. Auto on a
   non-Anthropic model sends no thinking/effort fields at all. */
function buildTestPayload(model, effort) {
    const payload = {
        model, max_tokens: 1,
        messages: [{ role: 'user', content: 'Hi' }],
        stream: false
    };
    const level = effectiveEffort(model, effort);
    if (level) {
        payload.output_config = { effort: level };
        if (isAnthropicModel(model)) { payload.thinking = { type: 'adaptive' }; }
    }
    return payload;
}
const REAL_TEST_TIMEOUT_MS = 20000;
/* Real 1-token POST /v1/messages against the loopback router. No auth
   header is sent and the settings token is never read: the local
   router does not require a key, and provider keys live in the
   router. A hang is cut at the timeout and the error names the
   provider and model instead of Computing forever. */
function realTestModel(host, port, model, effort, timeoutMs) {
    const http = require('http');
    const timeout = timeoutMs || REAL_TEST_TIMEOUT_MS;
    const provider = providerPrefix(model);
    const named = provider + ' · ' + model;
    const body = JSON.stringify(buildTestPayload(model, effort));
    const started = Date.now();
    return new Promise((resolve) => {
        let settled = false;
        const done = (v) => { if (!settled) { settled = true; resolve(v); } };
        const req = http.request({
            host, port, path: '/v1/messages', method: 'POST',
            headers: { 'content-type': 'application/json',
                       'anthropic-version': '2023-06-01',
                       'content-length': Buffer.byteLength(body) }
        }, (res) => {
            let text = '';
            res.on('data', (c) => { if (text.length < 65536) { text += c; } });
            res.on('end', () => {
                const ms = Date.now() - started;
                let detail = '';
                try {
                    const parsed = JSON.parse(text || '{}');
                    detail = (parsed.error && (parsed.error.message || parsed.error.type)) ||
                        parsed.message || '';
                    if (res.statusCode >= 200 && res.statusCode < 300 && parsed.type !== 'error') {
                        done({ ok: true, ms, statusCode: res.statusCode, reason: '', model, provider });
                        return;
                    }
                } catch (e) { detail = text.slice(0, 160); }
                done({ ok: false, ms, statusCode: res.statusCode, model, provider,
                       reason: named + ' failed: HTTP ' + res.statusCode +
                           (detail ? ' — ' + String(detail).slice(0, 200) : '') });
            });
            res.on('error', () => done({ ok: false, ms: Date.now() - started, model, provider,
                reason: named + ' failed while answering (HTTP ' + res.statusCode + ')' }));
        });
        req.setTimeout(timeout, () => {
            req.destroy();
            const wait = timeout >= 1000 ? Math.round(timeout / 1000) + 's' : timeout + ' ms';
            done({ ok: false, ms: Date.now() - started, model, provider, timedOut: true,
                   reason: named + ' timed out after ' + wait +
                       ' — the provider accepted the call but never answered, so it was not saved' });
        });
        req.once('error', (e) => {
            if (settled) { return; }
            done({ ok: false, ms: Date.now() - started, model, provider,
                   reason: 'no answer from the router at ' + host + ':' + port + ' for ' + named +
                       ' (' + (e.code || e.message) + ')' });
        });
        req.end(body);
    });
}
function parseModelList(body) {
    let parsed;
    try { parsed = JSON.parse(body || '{}'); } catch (e) { return null; }
    const rows = parsed.data || parsed.models;
    if (!Array.isArray(rows)) { return null; }
    const models = [];
    for (const m of rows) {
        const id = typeof m === 'string' ? m : (m && (m.id || m.name));
        if (typeof id === 'string' && id) {
            models.push({ id, provider: (m && (m.owned_by || m.provider)) || '' });
        }
    }
    return models;
}

/* ---------- Styx products: versions and updates ----------
   Router, Harness and Room install from npm into ~/.local; Skills and
   Stack are bundled with DarrenCode and update with the app itself.
   Recorded pins are only a fallback label when the registry cannot be
   reached: an update installs a version the live registry just named,
   verifies the installed version afterwards, and rolls back to the
   previous version when the install fails or lands on the wrong one. */
const PRODUCTS = [
    { id: 'router', name: 'Styx Router', pkg: 'styx-router', pin: '0.2.7' },
    { id: 'harness', name: 'Styx Harness', pkg: 'styx-harness', pin: '0.60.0' },
    { id: 'room', name: 'Styx Room', pkg: 'styxroom', pin: '0.1.5' },
    { id: 'skills', name: 'Styx Skills', pkg: null, bundled: true },
    { id: 'stack', name: 'Styx Stack', pkg: null, bundled: true }
];
function installedPackageVersion(home, pkg) {
    try {
        const parsed = JSON.parse(fs.readFileSync(
            path.join(home || os.homedir(), '.local', 'lib', 'node_modules', pkg, 'package.json'), 'utf8'));
        return typeof parsed.version === 'string' ? parsed.version : null;
    } catch (e) { return null; }
}
function productStatus(p) {
    if (p.bundled) { return 'bundled'; }
    if (!p.installed) { return 'missing'; }
    if (!p.latest) { return 'unknown'; }
    const c = compareVersions(p.installed, p.latest);
    return c === null ? 'unknown' : (c < 0 ? 'stale' : 'latest');
}
function needsUpdate(p) {
    return !p.bundled && p.latestLive && Boolean(p.latest) &&
        (!p.installed || compareVersions(p.installed, p.latest) < 0);
}
/* Update state machine, with npm behind deps.install so tests drive it
   with a mock. Products run one at a time; a failure rolls that product
   back and the rest still run. deps.onUpdate receives a snapshot after
   every change so the panel can show progress. */
async function runProductUpdates(products, deps) {
    const work = products.map((p) => Object.assign({}, p, { phase: 'idle', detail: '' }));
    const emit = () => { if (deps.onUpdate) { deps.onUpdate(work.map((p) => Object.assign({}, p))); } };
    const queue = work.filter(needsUpdate);
    for (const p of queue) { p.phase = 'waiting'; }
    emit();
    for (const p of queue) {
        const previous = p.installed;
        p.phase = 'installing';
        p.detail = 'installing ' + p.latest + '…';
        emit();
        let result = await deps.install(p.pkg, p.latest, (line) => { p.detail = line; emit(); });
        p.phase = 'verifying';
        p.detail = 'verifying ' + p.latest + '…';
        emit();
        let now = result.ok ? await deps.readInstalled(p.pkg) : null;
        if (result.ok && compareVersions(now, p.latest) !== 0) {
            result = { ok: false, error: 'installed version is ' + (now || 'unknown') + ', not ' + p.latest };
        }
        if (result.ok) {
            p.installed = now;
            p.phase = 'done';
            p.detail = p.latest + ' installed';
            p.status = productStatus(p);
            emit();
            continue;
        }
        const failure = result.error || 'install failed';
        if (previous) {
            p.phase = 'rolling-back';
            p.detail = 'update failed (' + failure + '), rolling back to ' + previous + '…';
            emit();
            const back = await deps.install(p.pkg, previous, (line) => { p.detail = line; emit(); });
            const restored = back.ok ? await deps.readInstalled(p.pkg) : null;
            p.installed = restored || previous;
            p.phase = 'failed';
            p.detail = back.ok && compareVersions(restored, previous) === 0
                ? 'update failed (' + failure + '); rolled back to ' + previous
                : 'update failed (' + failure + ') and rollback did not verify; installed version is ' + (restored || 'unknown');
        } else {
            p.phase = 'failed';
            p.detail = 'install failed (' + failure + '); nothing was installed before, so there is nothing to roll back to';
        }
        p.status = productStatus(p);
        emit();
    }
    return work;
}
function npmBinary(home) {
    const local = path.join(home || os.homedir(), '.local', 'bin', 'npm');
    return fs.existsSync(local) ? local : 'npm';
}
/* Spawned npm install, no terminal. Progress lines stream to onLine;
   the tail is kept for the failure message. */
function npmInstall(pkg, version, onLine) {
    const { spawn } = require('child_process');
    const home = os.homedir();
    const prefix = path.join(home, '.local');
    return new Promise((resolve) => {
        let tail = '';
        let settled = false;
        const done = (v) => { if (!settled) { settled = true; resolve(v); } };
        let child;
        try {
            child = spawn(npmBinary(home),
                ['install', '-g', '--prefix', prefix, pkg + '@' + version],
                { env: Object.assign({}, process.env, {
                    PATH: path.join(prefix, 'bin') + path.delimiter + (process.env.PATH || '')
                }) });
        } catch (e) {
            done({ ok: false, error: 'npm could not start (' + e.message + ')' });
            return;
        }
        const timer = setTimeout(() => {
            try { child.kill('SIGTERM'); } catch (e) { /* already gone */ }
            done({ ok: false, error: 'npm timed out after 10 minutes' });
        }, 600000);
        const onData = (chunk) => {
            tail = (tail + chunk.toString()).slice(-4000);
            const lines = tail.split('\n').map((l) => l.trim()).filter(Boolean);
            if (lines.length && onLine) { onLine(lines[lines.length - 1].slice(0, 140)); }
        };
        child.stdout.on('data', onData);
        child.stderr.on('data', onData);
        child.once('error', (e) => {
            clearTimeout(timer);
            done({ ok: false, error: 'npm could not start (' + e.message + ')' });
        });
        child.once('close', (code) => {
            clearTimeout(timer);
            if (code === 0) { done({ ok: true }); }
            else {
                const lines = tail.split('\n').map((l) => l.trim()).filter(Boolean);
                done({ ok: false, error: 'npm exited ' + code +
                    (lines.length ? ': ' + lines[lines.length - 1].slice(0, 160) : '') });
            }
        });
    });
}

/* ---------- Router restart through server.js child control ----------
   Same file protocol the StyxRoom panel uses: server.js writes
   ~/.darrencode/child-control/9router.state.json with the pid it
   spawned. Restart pauses the watcher, stops only that pid, then files
   a start request, so the updated install in ~/.local is what comes
   back up (server.js prefers it over the bundled copy). The running
   router is never killed without the user tapping Restart. */
const CHILD_CONTROL_DIR = path.join(os.homedir(), '.darrencode', 'child-control');
function childControlPath(name) { return path.join(CHILD_CONTROL_DIR, '9router.' + name); }
function sleep(ms) { return new Promise((resolve) => setTimeout(resolve, ms)); }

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
function probeHost(host) { return host === '[::1]' ? '::1' : host; }
let lastTest = '';
let lastTestOk = null;
let lastTestFix = [];
let savedModel = '';
let settingsError = '';
let settingsNote = '';
let runtime = { installed: null, latest: null, status: 'checking', updating: false, error: '' };
let runtimeContext = null;
let products = PRODUCTS.map((p) => Object.assign({}, p, {
    installed: null, latest: p.pin || null, latestLive: false,
    status: p.bundled ? 'bundled' : 'checking', phase: 'idle', detail: ''
}));
let productsChecked = false;
let updateRunning = false;
let updateSummary = '';
let restartOffered = false;
let restartNote = '';

/* Panel state in extension globalState: toggle (default ON), effort
   (default Auto), last router model, per-model health from the last
   real test, and the pre-router settings backup for toggle-off. */
function stateGet(key) {
    return runtimeContext && runtimeContext.globalState
        ? runtimeContext.globalState.get(key) : undefined;
}
function stateSet(key, value) {
    if (runtimeContext && runtimeContext.globalState) {
        runtimeContext.globalState.update(key, value);
    }
}
function useRouterModels() {
    const v = stateGet('styxRouter.useRouterModels');
    return v === undefined ? true : Boolean(v);
}
function effortSetting() { return normalizeEffort(stateGet('styxRouter.effort')); }
function modelHealthMap() {
    const v = stateGet('styxRouter.modelHealth');
    return (v && typeof v === 'object' && !Array.isArray(v)) ? v : {};
}
function recordHealth(model, result) {
    const map = modelHealthMap();
    map[model] = { ok: Boolean(result.ok), ms: result.ms || null,
                   reason: result.ok ? '' : (result.reason || ''), at: Date.now() };
    stateSet('styxRouter.modelHealth', map);
}
function setLastTest(result, model) {
    lastTestOk = Boolean(result.ok);
    lastTest = result.ok
        ? 'Test passed · real message to ' + model + ' answered in ' + result.ms + ' ms'
        : 'Test failed · ' + result.reason;
    lastTestFix = result.ok ? [] : ['restart-router', 'update-all', 'open-settings'];
}
function routerBaseUrl() {
    const { host, port } = routerAddress();
    return 'http://' + host + ':' + port;
}
function isRouted(claude, models) {
    return Boolean(claude && claude.model && claude.baseUrl &&
        claude.baseUrl.replace(/\/$/, '') === routerBaseUrl() &&
        (!models || models.some((m) => m.id === claude.model)));
}
function captureBackup(claude, models) {
    if (isRouted(claude, models)) { return; }
    stateSet('styxRouter.previousClaude', {
        model: claude.model, baseUrl: claude.baseUrl,
        effortLevel: claude.effortLevel, envEffort: claude.envEffort, at: Date.now()
    });
}
/* Test-before-save gate: a model is written only after a real
   1-token message through the router answers. A failure keeps the
   previous model and names the reason. */
async function saveModelAfterTest(model, models) {
    const { host, port } = routerAddress();
    const effort = effortSetting();
    const result = await realTestModel(probeHost(host), port, model, effort);
    recordHealth(model, result);
    setLastTest(result, model);
    if (!result.ok) {
        savedModel = '';
        settingsError = 'Not saved: ' + result.reason + '. Your previous model is kept.';
        settingsNote = '';
        return { ok: false, result };
    }
    captureBackup(readClaudeSettings(), models);
    const applied = applyClaudeModel(null, model, routerBaseUrl(), { effort });
    if (!applied.ok) {
        savedModel = '';
        settingsError = applied.error;
        settingsNote = '';
        return { ok: false, result };
    }
    savedModel = model;
    settingsError = '';
    settingsNote = (applied.created
        ? 'Created ~/.claude/settings.json. '
        : 'Saved after a real test passed in ' + result.ms + ' ms. ') +
        'Only the model, base URL and effort keys were written; every other field, ' +
        'including your token, stays untouched. Backup kept as settings.json.bak.';
    stateSet('styxRouter.lastModel', model);
    return { ok: true, result };
}
async function offerFix(provider, message) {
    const choice = await vscode.window.showWarningMessage(message,
        vscode.l10n.t('Restart router'), vscode.l10n.t('Update router'),
        vscode.l10n.t('Open settings'));
    if (choice === vscode.l10n.t('Restart router')) { await restartRouter(provider); }
    else if (choice === vscode.l10n.t('Update router')) { await updateAll(provider); }
    else if (choice === vscode.l10n.t('Open settings')) {
        const doc = await vscode.workspace.openTextDocument(vscode.Uri.file(claudeSettingsPath()));
        await vscode.window.showTextDocument(doc);
    }
}

async function refreshProducts(force) {
    const home = os.homedir();
    const { host, port } = routerAddress();
    const next = [];
    for (const def of PRODUCTS) {
        const prev = products.find((p) => p.id === def.id) || {};
        const p = Object.assign({}, def, {
            installed: null, latest: prev.latest || def.pin || null,
            latestLive: Boolean(prev.latestLive), phase: updateRunning ? (prev.phase || 'idle') : 'idle',
            detail: updateRunning ? (prev.detail || '') : ''
        });
        if (!def.bundled) {
            p.installed = installedPackageVersion(home, def.pkg);
            if (!p.installed && def.id === 'router') {
                const v = await probeHttp(probeHost(host), port, ['/api/version']);
                try {
                    const parsed = JSON.parse(v.body || '{}');
                    p.installed = parsed.version || parsed.current || null;
                } catch (e) { /* older router */ }
            }
            if (!p.installed && def.id === 'room') {
                const v = await probeHttp('127.0.0.1', 8787, ['/health']);
                try {
                    const parsed = JSON.parse(v.body || '{}');
                    p.installed = typeof parsed.version === 'string' ? parsed.version : null;
                } catch (e) { /* room down or older */ }
            }
            const latest = await latestNpmVersion(runtimeContext, def.pkg, force);
            if (latest.version) { p.latest = latest.version; }
            p.latestLive = latest.live;
        }
        p.status = productStatus(p);
        next.push(p);
    }
    if (!updateRunning) { products = next; }
    productsChecked = true;
    const router = products.find((p) => p.id === 'router');
    runtime = {
        installed: router ? router.installed : null,
        latest: router ? router.latest : null,
        status: router ? runtimeStatus(router.installed, router.latest) : 'checking',
        updating: updateRunning, error: ''
    };
    return products;
}

async function routerState() {
    const { host, port } = routerAddress();
    const url = 'http://' + host + ':' + port + '/';
    const health = await probeHttp(probeHost(host), port, ['/health', '/']);
    let models = [];
    let modelsAnswered = false;
    if (health.answered) {
        const list = await probeHttp(probeHost(host), port, ['/v1/models']);
        modelsAnswered = list.answered && list.statusCode === 200;
        models = parseModelList(list.body) || [];
    }
    const claude = readClaudeSettings();
    return {
        status: health.answered ? { label: 'Gateway live', tone: 'ok' } : { label: 'Gateway down', tone: 'down' },
        router: {
            running: health.answered, url, port,
            note: health.answered ? vscode.l10n.t('Health check answered {0}', health.statusCode) : 'no answer',
            models: models.length || null, providers: null,
            modelList: models.map((m) => {
                const rec = modelHealthMap()[m.id];
                return Object.assign({}, m, {
                    health: rec ? (rec.ok ? 'healthy' : 'broken') : 'untested',
                    healthReason: rec && !rec.ok ? (rec.reason || '') : '',
                    healthMs: rec && rec.ok ? (rec.ms || null) : null
                });
            }), testResult: lastTest, testOk: lastTestOk, testFix: lastTestFix, runtime
        },
        claude: {
            model: claude.model, baseUrl: claude.baseUrl,
            routerBaseUrl: 'http://' + host + ':' + port,
            exists: claude.exists, valid: claude.valid,
            error: settingsError || claude.error, note: settingsNote,
            savedModel, modelsAnswered,
            useRouterModels: useRouterModels(), effort: effortSetting(),
            staleModel: Boolean(claude.model && modelsAnswered &&
                !models.some((m) => m.id === claude.model)),
            canChange: health.answered && modelsAnswered && claude.valid,
            changeReason: !claude.valid ? 'Fix settings.json first, then change the model here.'
                : !health.answered ? 'Router is down, so there is no model list to pick from. Your current model above still stands.'
                : !modelsAnswered ? 'The gateway returned no model list, so there is nothing to pick from yet.'
                : ''
        },
        products,
        productsChecked,
        update: { running: updateRunning, summary: updateSummary,
                  restartOffered, restartNote,
                  canUpdate: !updateRunning && products.some(needsUpdate) },
        learning: learningState()
    };
}

/* Test is a real 1-token message to the current model, with the
   effort shape Claude Code will send. Plain result, or the reason
   plus Fix actions in the panel. */
async function testConnection() {
    const { host, port } = routerAddress();
    const claude = readClaudeSettings();
    if (!claude.model) {
        lastTestOk = false;
        lastTest = 'Test failed · no model is set in settings.json yet. Change the model first.';
        lastTestFix = ['change-model'];
        return lastTest;
    }
    const result = await realTestModel(probeHost(host), port, claude.model, effortSetting());
    recordHealth(claude.model, result);
    setLastTest(result, claude.model);
    return lastTest;
}

async function changeModel(provider) {
    const { host, port } = routerAddress();
    const claude = readClaudeSettings();
    if (!claude.valid) {
        settingsError = claude.error;
        provider.push();
        return;
    }
    const list = await probeHttp(probeHost(host), port, ['/v1/models']);
    const models = list.answered ? parseModelList(list.body) : null;
    if (!models) {
        vscode.window.showWarningMessage(vscode.l10n.t('The router returned no model list, so there is nothing to pick from yet.'));
        provider.push();
        return;
    }
    const current = claude.model;
    const items = [];
    for (const g of groupModels(models, modelHealthMap(), current)) {
        items.push({ label: g.group, kind: -1, modelId: undefined });
        for (const m of g.items) {
            const health = m.health === 'healthy'
                ? 'healthy' + (m.ms ? ' · real test ' + m.ms + ' ms' : '')
                : m.health === 'broken' ? 'broken · ' + (m.reason || 'last real test failed')
                : m.health === 'stale' ? m.reason
                : 'not tested yet';
            items.push({
                label: (m.current ? '$(check) ' : '') + m.id,
                description: (m.current ? 'current · ' : '') + health,
                modelId: m.id
            });
        }
    }
    items.push({ label: 'Custom model id…', description: 'type any model the router serves', modelId: null });
    const pick = await vscode.window.showQuickPick(items, {
        placeHolder: vscode.l10n.t('Pick a model for Claude Code (a real test runs before it is saved)'),
        matchOnDescription: true
    });
    if (!pick || pick.modelId === undefined) { return; }
    let model = pick.modelId;
    if (!model) {
        model = await vscode.window.showInputBox({
            prompt: vscode.l10n.t('Model id the router serves'),
            placeHolder: vscode.l10n.t('model-id'),
            validateInput: (v) => validModelId((v || '').trim()) ? null : vscode.l10n.t('Enter a model id with no spaces.')
        });
        if (!model) { return; }
        model = model.trim();
    }
    const saved = await saveModelAfterTest(model, models);
    provider.push();
    if (!saved.ok && saved.result && !saved.result.ok) {
        await offerFix(provider, 'Model not saved. ' + saved.result.reason +
            '. Your previous model is kept.');
        provider.push();
    }
}

/* Auto mode, ON by default: on activation, health-check the router
   (it auto-starts with DarrenCode, so poll briefly), then sync Claude
   settings to the last router model when the current model is not a
   router model. The sync passes the same real-test gate as a pick.
   Already routed: only the Auto effort clamp is applied. */
async function autoSyncRouterModel(provider, attempts) {
    if (!useRouterModels()) { return { ok: false, skipped: true }; }
    const { host, port } = routerAddress();
    let answered = false;
    const tries = attempts || 15;
    for (let i = 0; i < tries && !answered; i++) {
        answered = (await probeHttp(probeHost(host), port, ['/health', '/'])).answered;
        if (!answered && i + 1 < tries) {
            await new Promise((r) => { const t = setTimeout(r, 2000); if (t.unref) { t.unref(); } });
        }
    }
    if (!answered) {
        settingsNote = 'Use Styx Router models is On, but the router did not answer, so Claude settings were left as they were.';
        if (provider) { provider.push(); }
        return { ok: false };
    }
    const list = await probeHttp(probeHost(host), port, ['/v1/models']);
    const models = list.answered ? parseModelList(list.body) : null;
    if (!models || !models.length) {
        settingsNote = 'The router returned no model list, so your current model was kept.';
        if (provider) { provider.push(); }
        return { ok: false };
    }
    const claude = readClaudeSettings();
    if (!claude.valid) {
        settingsError = claude.error;
        if (provider) { provider.push(); }
        return { ok: false };
    }
    if (isRouted(claude, models)) {
        stateSet('styxRouter.lastModel', claude.model);
        if (effortSetting() === 'auto' && !isAnthropicModel(claude.model) &&
            (claude.effortLevel || claude.envEffort)) {
            const result = await realTestModel(probeHost(host), port, claude.model, 'auto');
            recordHealth(claude.model, result);
            setLastTest(result, claude.model);
            applyClaudeEffort(null, claude.model, 'auto');
            settingsNote = 'Effort Auto clamped for ' + claude.model +
                ': Anthropic thinking/effort fields removed from settings.';
        }
        if (provider) { provider.push(); }
        return { ok: true, already: true };
    }
    const health = modelHealthMap();
    const last = stateGet('styxRouter.lastModel');
    const candidates = [];
    const add = (id) => { if (id && candidates.indexOf(id) < 0 &&
        models.some((m) => m.id === id)) { candidates.push(id); } };
    add(last);
    const healthy = models.find((m) => health[m.id] && health[m.id].ok);
    if (healthy) { add(healthy.id); }
    if (!candidates.length && models.length) { candidates.push(models[0].id); }
    let lastFailure = null;
    for (const candidate of candidates.slice(0, 2)) {
        const saved = await saveModelAfterTest(candidate, models);
        if (saved.ok) {
            settingsNote = 'Use Styx Router models is On: Claude Code synced to ' +
                candidate + ' after a real test passed in ' + saved.result.ms + ' ms.';
            if (provider) { provider.push(); }
            return { ok: true };
        }
        lastFailure = saved;
    }
    if (lastFailure) {
        settingsNote = 'Use Styx Router models is On, but no router model passed the real test, so Claude settings were left as they were.';
    }
    if (provider) { provider.push(); }
    return { ok: false };
}

async function toggleRouterModels(provider) {
    if (useRouterModels()) {
        const backup = stateGet('styxRouter.previousClaude');
        const claude = readClaudeSettings();
        const restore = (backup && typeof backup === 'object') ? backup
            : { model: claude.model, baseUrl: null,
                effortLevel: claude.effortLevel, envEffort: null };
        const result = restoreClaudeSettings(null, restore);
        if (!result.ok) {
            settingsError = result.error;
            provider.push();
            return;
        }
        stateSet('styxRouter.useRouterModels', false);
        savedModel = '';
        settingsError = '';
        settingsNote = backup
            ? 'Use Styx Router models is Off: previous model and base URL restored.'
            : 'Use Styx Router models is Off: router base URL removed (no previous model was stored).';
        provider.push();
        return;
    }
    stateSet('styxRouter.useRouterModels', true);
    settingsNote = 'Use Styx Router models is On: syncing Claude Code to a router model…';
    provider.push();
    await autoSyncRouterModel(provider, 5);
    provider.push();
}

async function changeEffort(provider) {
    const current = effortSetting();
    const claude = readClaudeSettings();
    const labels = { auto: 'Auto', low: 'Low', medium: 'Medium', high: 'High', xhigh: 'XHigh' };
    const items = EFFORT_LEVELS.map((level) => ({
        label: (level === current ? '$(check) ' : '') + labels[level],
        description: level === 'auto'
            ? 'recommended · non-Anthropic models get no thinking/effort fields'
            : 'manual · written to settings env',
        effortId: level
    }));
    const pick = await vscode.window.showQuickPick(items, {
        placeHolder: vscode.l10n.t('Effort for Claude Code through the router')
    });
    if (!pick || pick.effortId === current) { return; }
    const next = pick.effortId;
    if ((next === 'high' || next === 'xhigh') && claude.model && !isAnthropicModel(claude.model)) {
        const confirmLabel = next === 'xhigh'
            ? vscode.l10n.t('Use XHigh anyway') : vscode.l10n.t('Use High anyway');
        const choice = await vscode.window.showWarningMessage(
            vscode.l10n.t('{0} effort sends Anthropic thinking/effort fields to {1}, a non-Anthropic model. That is the shape that can hang or be rejected upstream. Auto clamps it away.', labels[next], claude.model),
            { modal: true }, confirmLabel);
        if (choice !== confirmLabel) {
            settingsNote = 'Effort kept on ' + labels[current] + '.';
            provider.push();
            return;
        }
    }
    if (claude.model && useRouterModels()) {
        const { host, port } = routerAddress();
        const result = await realTestModel(probeHost(host), port, claude.model, next);
        recordHealth(claude.model, result);
        setLastTest(result, claude.model);
        if (!result.ok) {
            settingsError = 'Effort not saved: ' + result.reason + '. Effort stays ' + labels[current] + '.';
            provider.push();
            await offerFix(provider, settingsError);
            provider.push();
            return;
        }
    }
    stateSet('styxRouter.effort', next);
    if (claude.model && claude.valid) { applyClaudeEffort(null, claude.model, next); }
    settingsError = '';
    settingsNote = 'Effort set to ' + labels[next] + (next === 'auto'
        ? ': env override removed' +
          (claude.model && !isAnthropicModel(claude.model) ? ', effort fields clamped for this model.' : '.')
        : ': written to settings env and effortLevel.');
    provider.push();
}

async function updateAll(provider) {
    if (updateRunning) { return; }
    await refreshProducts(true);
    const queue = products.filter(needsUpdate);
    if (!queue.length) {
        updateSummary = products.some((p) => !p.bundled && !p.latestLive)
            ? 'npm could not be reached, so latest versions are unknown and nothing was installed. Recheck when you are back online.'
            : 'Everything is already on the latest version.';
        provider.push();
        return;
    }
    updateRunning = true;
    updateSummary = '';
    restartOffered = false;
    restartNote = '';
    provider.push();
    let results;
    try {
        results = await runProductUpdates(products, {
            install: npmInstall,
            readInstalled: async (pkg) => installedPackageVersion(null, pkg),
            onUpdate: (snapshot) => { products = snapshot; provider.push(); }
        });
    } finally {
        updateRunning = false;
    }
    products = results;
    const updated = results.filter((p) => p.phase === 'done');
    const failed = results.filter((p) => p.phase === 'failed');
    restartOffered = updated.some((p) => p.id === 'router');
    const parts = [];
    if (updated.length) {
        parts.push('Updated ' + updated.map((p) => p.name + ' ' + p.latest).join(', ') + '.');
    }
    if (failed.length) {
        parts.push('Failed: ' + failed.map((p) => p.name).join(', ') + ' (see the row for what happened).');
    }
    if (updated.some((p) => p.id === 'room')) {
        parts.push('Restart DarrenCode to run the new Styx Room.');
    }
    updateSummary = parts.join(' ') || 'Nothing needed updating.';
    runtime = Object.assign({}, runtime, { updating: false });
    provider.push();
    const message = 'Styx update finished. ' + updateSummary;
    if (restartOffered) {
        const choice = await vscode.window.showInformationMessage(message, vscode.l10n.t('Restart router'), vscode.l10n.t('Later'));
        if (choice === vscode.l10n.t('Restart router')) { await restartRouter(provider); }
    } else {
        vscode.window.showInformationMessage(message);
    }
}

async function restartRouter(provider) {
    const { host, port } = routerAddress();
    restartNote = 'Restarting router…';
    provider.push();
    const answering = async () => (await probeHttp(probeHost(host), port, ['/health', '/'])).answered;
    let state = null;
    try { state = JSON.parse(fs.readFileSync(childControlPath('state.json'), 'utf8')); }
    catch (e) { state = null; }
    const pid = state && typeof state.pid === 'number' ? state.pid : null;
    if (await answering()) {
        if (!pid) {
            restartNote = 'Could not find the router process server.js started, so it was left running. Reopen DarrenCode to run the updated router.';
            provider.push();
            return;
        }
        try {
            fs.mkdirSync(CHILD_CONTROL_DIR, { recursive: true });
            fs.writeFileSync(childControlPath('paused'), '');
        } catch (e) { /* marker best effort; pid stop below still applies */ }
        try { process.kill(pid, 'SIGTERM'); } catch (e) { /* already gone */ }
        let quiet = false;
        for (let i = 0; i < 10 && !quiet; i++) { await sleep(500); quiet = !(await answering()); }
        if (!quiet) {
            try { process.kill(pid, 'SIGKILL'); } catch (e) { /* already gone */ }
            for (let i = 0; i < 20 && !quiet; i++) { await sleep(500); quiet = !(await answering()); }
        }
        if (!quiet) {
            try { fs.unlinkSync(childControlPath('paused')); } catch (e) { /* already clear */ }
            restartNote = 'The router did not stop, so it is still running the old version. Nothing else was changed.';
            provider.push();
            return;
        }
    }
    try {
        fs.mkdirSync(CHILD_CONTROL_DIR, { recursive: true });
        try { fs.unlinkSync(childControlPath('paused')); } catch (e) { /* already clear */ }
        fs.writeFileSync(childControlPath('start'), '');
    } catch (e) {
        restartNote = 'Could not file the router start request (' + (e.code || e.message) + '). Reopen DarrenCode to start it.';
        provider.push();
        return;
    }
    let up = false;
    for (let i = 0; i < 60 && !up; i++) { await sleep(500); up = await answering(); }
    restartOffered = false;
    restartNote = up
        ? 'Router restarted and answering. It now runs the updated install.'
        : 'Router did not come back within 30 seconds. Reopen DarrenCode, or check ~/.9router/launcher.log.';
    if (up && readClaudeSettings().model) { await testConnection(); }
    provider.push();
    vscode.window.showInformationMessage(restartNote);
}

class RouterViewProvider {
    constructor(context) { this.context = context; this.view = undefined; this.timer = undefined; }
    resolveWebviewView(view) {
        this.view = view;
        view.webview.options = dashboardOptions(this.context);
        view.webview.html = dashboardHtml(this.context, view.webview, {
            app: 'router', heading: 'Styx Router',
            tabs: [{ id: 'main', label: 'Gateway' }, { id: 'learning', label: 'Learning' }],
            state: { status: { label: 'Checking', tone: 'busy' }, router: {}, claude: {},
                     products, update: { running: updateRunning }, learning: learningState() }
        });
        view.webview.onDidReceiveMessage(async (m) => {
            if (m.command === 'ready' || m.command === 'refresh' || m.command === 'recheck-products') {
                await refreshProducts(m.command !== 'ready');
                this.push();
            } else if (m.command === 'open') {
                const { host, port } = routerAddress();
                vscode.env.openExternal(vscode.Uri.parse('http://' + host + ':' + port + '/'));
            } else if (m.command === 'terminal') {
                const t = vscode.window.createTerminal({ name: 'Styx Router' });
                t.show(); t.sendText('echo "Styx Router dashboard: http://127.0.0.1:' + routerAddress().port + '/"');
            } else if (m.command === 'change-model') {
                await changeModel(this);
            } else if (m.command === 'toggle-router-models') {
                await toggleRouterModels(this);
            } else if (m.command === 'change-effort') {
                await changeEffort(this);
            } else if (m.command === 'open-settings') {
                const doc = await vscode.workspace.openTextDocument(
                    vscode.Uri.file(claudeSettingsPath()));
                await vscode.window.showTextDocument(doc);
            } else if (m.command === 'update-all' || m.command === 'update-runtime') {
                await updateAll(this);
            } else if (m.command === 'restart-router') {
                await restartRouter(this);
            } else if (m.command === 'dismiss-restart') {
                restartOffered = false;
                restartNote = 'The running router keeps its old version until it restarts.';
                this.push();
            } else if (m.command === 'route-test' || m.command === 'test-connection') {
                await testConnection();
                this.push();
            }
        });
        view.onDidChangeVisibility(() => {
            if (view.visible) { this.push(); this.startTimer(); } else { this.stopTimer(); }
        });
        view.onDidDispose(() => { this.view = undefined; this.stopTimer(); });
        refreshProducts(false).then(() => this.push());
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
        }),
        vscode.commands.registerCommand('darrencode.styxRouter.changeModel', () => changeModel(provider)),
        vscode.commands.registerCommand('darrencode.styxRouter.testConnection', async () => {
            const result = await testConnection();
            provider.push();
            vscode.window.showInformationMessage(result);
        }),
        vscode.commands.registerCommand('darrencode.styxRouter.updateAll', () => updateAll(provider)),
        vscode.commands.registerCommand('darrencode.styxRouter.toggleRouterModels', () => toggleRouterModels(provider)),
        vscode.commands.registerCommand('darrencode.styxRouter.changeEffort', () => changeEffort(provider))
    );
    autoSyncRouterModel(provider).then(() => provider.push()).catch(() => {});
}
function deactivate() {}
module.exports = { activate, deactivate, _test: {
    compareVersions, runtimeStatus, updateCommand,
    readClaudeSettings, applyClaudeModel, applyClaudeEffort, restoreClaudeSettings,
    validModelId, parseModelList, isAnthropicModel, normalizeEffort, effectiveEffort,
    buildTestPayload, providerPrefix, groupModels, realTestModel, REAL_TEST_TIMEOUT_MS,
    PRODUCTS, productStatus, needsUpdate, runProductUpdates,
    installedPackageVersion, latestNpmVersion
} };
