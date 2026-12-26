'use strict';
const assert = require('assert');
const Module = require('module');
const fs = require('fs');
const os = require('os');
const path = require('path');
const originalLoad = Module._load;
Module._load = function (request, parent, isMain) {
  if (request === 'vscode') {
    return {
      Uri: { joinPath: (...parts) => parts.join('/') },
      workspace: { workspaceFolders: [], getConfiguration: () => ({ get: (k, d) => d }) },
      window: {}, commands: {}, env: {}, l10n: { t: (s) => s }
    };
  }
  return originalLoad.apply(this, arguments);
};
for (const name of ['styx-harness', 'styx-router']) {
  const ext = require(path.join(__dirname, '..', 'extensions', name, 'extension.js'));
  assert.strictEqual(ext._test.compareVersions('0.14.0', '0.22.0'), -1);
  assert.strictEqual(ext._test.compareVersions('0.1.2', '0.1.2'), 0);
  assert.strictEqual(ext._test.runtimeStatus(null, '0.14.0'), 'missing');
  assert.strictEqual(ext._test.runtimeStatus('0.14.0', null), 'unknown-latest');
  assert.ok(ext._test.updateCommand('styx-harness').includes('styx-harness@latest'));
}
const skills = require(path.join(__dirname, '..', 'extensions', 'styx-skills', 'extension.js'));
const seedRoot = path.join(__dirname, '..', 'android/app/src/main/assets/seed/home/dot-claude/skills');
for (const name of ['styx', 'ponytail', 'karpathy-guidelines']) {
  const skill = skills._test.parseSkill(seedRoot, name, 'seed');
  assert.ok(skill && skill.name, name + ' parses');
  assert.ok(skill.description, name + ' has description');
  console.log(name + ': ' + skill.name + ' parsed from ' + skill.path);
}
/* Theme following: every Styx panel colour is a --vscode-* theme
   variable, so panels follow every DarrenCode theme and repaint live.
   Hex may survive only as the fallback inside a var(--vscode-...) call,
   for a page VS Code never themed. No manual theme toggle remains. */
const root = path.join(__dirname, '..');
const cssCopies = [];
for (const name of ['styx-harness', 'styx-router', 'styx-skills', 'styx-stack', 'superhive']) {
  cssCopies.push(path.join(root, 'extensions', name, 'media', 'dashboard.css'));
}
const assets = path.join(root, 'android/app/src/main/assets/extensions');
for (const dir of fs.readdirSync(assets)) {
  const css = path.join(assets, dir, 'media', 'dashboard.css');
  if (dir.startsWith('darrencode.') && fs.existsSync(css)) cssCopies.push(css);
}
const requiredVars = [
  '--vscode-sideBar-background', '--vscode-editor-background',
  '--vscode-foreground', '--vscode-descriptionForeground',
  '--vscode-textLink-foreground', '--vscode-button-background',
  '--vscode-button-foreground', '--vscode-charts-green',
  '--vscode-editorWarning-foreground', '--vscode-errorForeground',
  '--vscode-sideBar-border', '--vscode-focusBorder',
  '--vscode-diffEditor-insertedTextBackground',
  '--vscode-diffEditor-removedTextBackground',
  '--vscode-contrastBorder', '--vscode-font-family',
  '--vscode-editor-font-family'
];
let firstCss = null;
for (const file of cssCopies) {
  const css = fs.readFileSync(file, 'utf8');
  if (firstCss === null) firstCss = css;
  assert.strictEqual(css, firstCss, file + ' matches the shared dashboard.css');
  for (const v of requiredVars) assert.ok(css.includes('var(' + v), file + ' uses ' + v);
  for (const line of css.split('\n')) {
    if (/#[0-9a-fA-F]{3,8}\b/.test(line)) {
      assert.ok(line.includes('var(--vscode-'),
        file + ' hex outside a theme-variable fallback: ' + line.trim());
    }
  }
  assert.ok(!css.includes('data-theme'), file + ' has no manual theme override');
  // Native match: Styx reads as DarrenCode (Dark Modern default), not a
  // separate editorial product. No serif display face may return.
  assert.ok(!/Newsreader|Barlow|Georgia|serif/.test(css.replace(/sans-serif/g, '')),
    file + ' uses the editor UI font, no serif or bundled display face');
  assert.ok(!css.includes('@font-face') && !css.includes('woff2'),
    file + ' bundles no webfont');
  assert.ok(!/font-family:(?!var\(--)/.test(css),
    file + ' every font-family goes through a --vscode-* token');
  assert.ok(css.includes('--sans:var(--vscode-font-family') &&
    css.includes('--mono:var(--vscode-editor-font-family'),
    file + ' UI and code type follow the editor fonts');
  assert.ok(css.includes('font-size:13px') && !/font-size:(1[7-9]|2\d)(\.\d+)?px/.test(css),
    file + ' stays on the 13px native UI scale');
  for (const v of ['--vscode-input-background', '--vscode-input-border',
      '--vscode-input-placeholderForeground', '--vscode-tab-activeForeground',
      '--vscode-list-hoverBackground', '--vscode-button-secondaryBackground']) {
    assert.ok(css.includes('var(' + v), file + ' uses ' + v);
  }
  assert.ok(!/masthead|wordmark|tally|double-rule/.test(css),
    file + ' has no editorial masthead or ledger residuals');
  assert.ok(!fs.existsSync(path.join(path.dirname(file), 'fonts')),
    file + ' ships no bundled font directory');
  const js = fs.readFileSync(file.replace(/dashboard\.css$/, 'dashboard.js'), 'utf8');
  assert.ok(!js.includes('themebtn') && !js.includes('data-theme'),
    file + ' dashboard.js has no theme toggle');
  assert.ok(!/masthead|wordmark|tally|ledger|Newsreader|Barlow/.test(js),
    file + ' dashboard.js has no editorial residuals');
}
const stackIcon = fs.readFileSync(
  path.join(root, 'extensions/styx-stack/media/styx-stack.svg'), 'utf8');
assert.ok(stackIcon.includes('currentColor') && !/#[0-9a-fA-F]{3,8}\b/.test(stackIcon),
  'styx-stack icon follows the activity bar theme colour');

/* Claude Code settings merge: only model + env.ANTHROPIC_BASE_URL may
   change. The dummy token and every other field must survive byte for
   byte as parsed values, a .bak must hold the previous file, invalid
   JSON must be refused untouched, and a missing file is created
   minimal. The token value is never asserted into output. */
const router = require(path.join(__dirname, '..', 'extensions', 'styx-router', 'extension.js'));
{
  const home = fs.mkdtempSync(path.join(os.tmpdir(), 'styx-settings-'));
  const dir = path.join(home, '.claude');
  fs.mkdirSync(dir, { recursive: true });
  const file = path.join(dir, 'settings.json');
  const before = {
    model: 'old-model',
    env: { ANTHROPIC_BASE_URL: 'http://127.0.0.1:20128', ANTHROPIC_AUTH_TOKEN: 'dummy-token-value' },
    permissions: { allow: ['Bash(ls)'] },
    modelOverrides: { 'old-model': 'x' },
    effortLevel: 'high'
  };
  fs.writeFileSync(file, JSON.stringify(before, null, 2) + '\n');
  const read = router._test.readClaudeSettings(home);
  assert.strictEqual(read.model, 'old-model');
  assert.ok(!JSON.stringify(read).includes('dummy-token-value'),
    'readClaudeSettings never surfaces the token');
  const applied = router._test.applyClaudeModel(home, 'new-model', 'http://127.0.0.1:20128');
  assert.strictEqual(applied.ok, true, applied.error);
  const after = JSON.parse(fs.readFileSync(file, 'utf8'));
  assert.strictEqual(after.model, 'new-model');
  assert.strictEqual(after.env.ANTHROPIC_BASE_URL, 'http://127.0.0.1:20128');
  assert.strictEqual(after.env.ANTHROPIC_AUTH_TOKEN, 'dummy-token-value', 'token preserved');
  assert.deepStrictEqual(after.permissions, before.permissions, 'permissions preserved');
  assert.deepStrictEqual(after.modelOverrides, before.modelOverrides, 'modelOverrides preserved');
  assert.strictEqual(after.effortLevel, 'high', 'effort preserved');
  assert.strictEqual(fs.readFileSync(file + '.bak', 'utf8'),
    JSON.stringify(before, null, 2) + '\n', '.bak holds the previous file');
  assert.ok(!fs.readdirSync(dir).some((n) => n.includes('.tmp-')), 'no temp file left behind');

  // Invalid JSON: refused, file and .bak untouched.
  fs.writeFileSync(file, '{not json');
  const bakBefore = fs.readFileSync(file + '.bak', 'utf8');
  const refused = router._test.applyClaudeModel(home, 'new-model', 'http://127.0.0.1:20128');
  assert.strictEqual(refused.ok, false);
  assert.strictEqual(fs.readFileSync(file, 'utf8'), '{not json', 'invalid JSON never overwritten');
  assert.strictEqual(fs.readFileSync(file + '.bak', 'utf8'), bakBefore, '.bak untouched on refusal');
  assert.strictEqual(router._test.readClaudeSettings(home).valid, false);

  // Missing file: created with model + base URL only.
  const home2 = fs.mkdtempSync(path.join(os.tmpdir(), 'styx-settings-new-'));
  const created = router._test.applyClaudeModel(home2, 'm1', 'http://127.0.0.1:20128');
  assert.strictEqual(created.ok, true, created.error);
  assert.strictEqual(created.created, true);
  assert.deepStrictEqual(
    JSON.parse(fs.readFileSync(path.join(home2, '.claude', 'settings.json'), 'utf8')),
    { model: 'm1', env: { ANTHROPIC_BASE_URL: 'http://127.0.0.1:20128' } });
  assert.strictEqual(router._test.applyClaudeModel(home2, 'bad model', 'x').ok, false,
    'model id with spaces refused');
  assert.deepStrictEqual(router._test.parseModelList('{"data":[{"id":"a","owned_by":"p"}]}'),
    [{ id: 'a', provider: 'p' }]);
  assert.strictEqual(router._test.parseModelList('junk'), null, 'junk model list is null, not a crash');
  console.log('claude settings merge checks passed');
}

/* Native identity guards: no marketing subtitle or lede, no custom
   stat grid, no type above the 13px native scale, and every dashboard
   copy (5 extensions + 5 APK assets) byte-identical, js and css. */
{
  const jsCopies = cssCopies.map((f) => f.replace(/dashboard\.css$/, 'dashboard.js'));
  assert.strictEqual(cssCopies.length, 10, 'ten dashboard copies guarded');
  const firstJs = fs.readFileSync(jsCopies[0], 'utf8');
  for (const file of jsCopies) {
    assert.strictEqual(fs.readFileSync(file, 'utf8'), firstJs, file + ' matches the shared dashboard.js');
  }
  assert.ok(!/subtitle|lede|class="grid"|class="stat"/.test(firstJs),
    'dashboard.js has no marketing subtitle, lede, or stat grid');
  assert.ok(!/font-size:(1[4-9]|2\d)(\.\d+)?px/.test(firstCss),
    'dashboard.css has no type above 13px');
  assert.ok(!/\.lede\{|\.grid\{|\.stat[ {.]/ .test(firstCss),
    'dashboard.css has no lede or stat-grid rules');
  for (const name of ['styx-harness', 'styx-router', 'styx-skills', 'styx-stack', 'superhive']) {
    const ext = fs.readFileSync(path.join(root, 'extensions', name, 'extension.js'), 'utf8');
    assert.ok(!ext.includes('subtitle:'), name + ' panel boots with no marketing subtitle');
  }
  for (const needle of ['Claude Code', 'Styx products', 'Change\\u2026', 'Update all',
                        'Restart router', 'bundled with DarrenCode', 'test-connection',
                        'change-model', 'update-all', 'recheck-products',
                        'Use Styx Router models', 'Effort', 'toggle-router-models',
                        'change-effort', 'stale']) {
    assert.ok(firstJs.includes(needle), 'dashboard.js renders ' + needle);
  }
  const server = fs.readFileSync(
    path.join(root, 'android/app/src/main/assets/server.js'), 'utf8');
  assert.ok(server.includes("localStyxInstallDir('styx-router'") &&
            server.includes("localStyxInstallDir('styxroom'"),
    'server.js prefers updated ~/.local installs over the bundles');
  console.log('native identity guard checks passed (10 dashboard copies identical)');
}

/* Update state machine with mock npm: success verifies, failure and
   wrong-version roll back, other products continue, bundled/latest/
   registry-unknown products are never installed. */
async function updateMachineChecks() {
  const base = [
    { id: 'router', name: 'Styx Router', pkg: 'styx-router', installed: '0.1.2', latest: '0.2.1', latestLive: true },
    { id: 'harness', name: 'Styx Harness', pkg: 'styx-harness', installed: '0.14.0', latest: '0.14.0', latestLive: true },
    { id: 'room', name: 'Styx Room', pkg: 'styxroom', installed: '0.1.0', latest: '0.1.3', latestLive: true },
    { id: 'skills', name: 'Styx Skills', pkg: null, bundled: true, installed: null, latest: null, latestLive: false },
    { id: 'stack', name: 'Styx Stack', pkg: null, bundled: true, installed: null, latest: null, latestLive: false }
  ];
  // Success path.
  {
    const installed = { 'styx-router': '0.1.2', 'styxroom': '0.1.0' };
    const calls = [];
    const out = await router._test.runProductUpdates(base, {
      install: async (pkg, version) => { calls.push(pkg + '@' + version); installed[pkg] = version; return { ok: true }; },
      readInstalled: async (pkg) => installed[pkg] || null
    });
    assert.deepStrictEqual(calls, ['styx-router@0.2.1', 'styxroom@0.1.3'],
      'only stale npm products install, in order');
    assert.strictEqual(out[0].phase, 'done');
    assert.strictEqual(out[0].installed, '0.2.1');
    assert.strictEqual(out[2].phase, 'done');
    assert.strictEqual(out[1].phase, 'idle', 'latest product untouched');
    assert.strictEqual(out[3].phase, 'idle', 'bundled product untouched');
  }
  // Install failure rolls back; the next product still runs.
  {
    const installed = { 'styx-router': '0.1.2', 'styxroom': '0.1.0' };
    const calls = [];
    const out = await router._test.runProductUpdates(base, {
      install: async (pkg, version) => {
        calls.push(pkg + '@' + version);
        if (pkg === 'styx-router' && version === '0.2.1') { return { ok: false, error: 'npm exited 1' }; }
        installed[pkg] = version; return { ok: true };
      },
      readInstalled: async (pkg) => installed[pkg] || null
    });
    assert.deepStrictEqual(calls, ['styx-router@0.2.1', 'styx-router@0.1.2', 'styxroom@0.1.3'],
      'failure rolls back to the previous version, then continues');
    assert.strictEqual(out[0].phase, 'failed');
    assert.ok(out[0].detail.includes('rolled back to 0.1.2'), out[0].detail);
    assert.strictEqual(out[2].phase, 'done', 'other products continue after a failure');
  }
  // Wrong version after install is a failure and rolls back.
  {
    const installed = { 'styx-router': '0.1.2', 'styxroom': '0.1.0' };
    const out = await router._test.runProductUpdates(base, {
      install: async (pkg, version) => {
        installed[pkg] = (pkg === 'styx-router' && version === '0.2.1') ? '0.2.0' : version;
        return { ok: true };
      },
      readInstalled: async (pkg) => installed[pkg] || null
    });
    assert.strictEqual(out[0].phase, 'failed');
    assert.ok(out[0].detail.includes('rolled back to 0.1.2'), out[0].detail);
    assert.strictEqual(installed['styx-router'], '0.1.2');
  }
  // Registry unknown: nothing installs, however stale the pin looks.
  {
    const offline = base.map((p) => Object.assign({}, p, { latestLive: false }));
    let calls = 0;
    const out = await router._test.runProductUpdates(offline, {
      install: async () => { calls++; return { ok: true }; },
      readInstalled: async () => null
    });
    assert.strictEqual(calls, 0, 'no live registry answer, no install');
    assert.ok(out.every((p) => p.phase === 'idle'));
  }
  // Missing product installs; a failed first install has no rollback.
  {
    const missing = [Object.assign({}, base[0], { installed: null })];
    const out = await router._test.runProductUpdates(missing, {
      install: async () => ({ ok: false, error: 'npm exited 1' }),
      readInstalled: async () => null
    });
    assert.strictEqual(out[0].phase, 'failed');
    assert.ok(out[0].detail.includes('nothing to roll back'), out[0].detail);
  }
  assert.strictEqual(router._test.compareVersions('0.2.1', '0.10.0'), -1, 'numeric version compare');
  console.log('update state machine checks passed');
}

/* Router model fix: effort clamp table, exact test payload, grouped
   picker health + stale marking, toggle-off restore, and the real
   1-token message test (healthy, broken, hang timeout naming the
   provider/model). Dummy token must survive every write. */
async function routerModelChecks() {
  const t = router._test;
  assert.strictEqual(t.isAnthropicModel('claude-opus-5-5'), true);
  assert.strictEqual(t.isAnthropicModel('anthropic/claude-sonnet-4-5'), true);
  assert.strictEqual(t.isAnthropicModel('cmc/deepseek/deepseek-v4.1-flash'), false);
  // Effort clamp table: Auto never sends effort fields; manual does,
  // and thinking only for Anthropic models.
  const deep = 'cmc/deepseek/deepseek-v4.1-flash';
  assert.deepStrictEqual(t.buildTestPayload(deep, 'auto'), {
    model: deep, max_tokens: 1,
    messages: [{ role: 'user', content: 'Hi' }], stream: false
  }, 'auto + non-Anthropic: no thinking/effort fields');
  assert.strictEqual(t.buildTestPayload('claude-opus-5-5', 'auto').output_config, undefined);
  assert.deepStrictEqual(t.buildTestPayload(deep, 'high').output_config, { effort: 'high' });
  assert.strictEqual(t.buildTestPayload(deep, 'high').thinking, undefined,
    'manual high on non-Anthropic: effort field only, no thinking');
  assert.deepStrictEqual(t.buildTestPayload('claude-opus-5-5', 'high').thinking,
    { type: 'adaptive' });
  assert.strictEqual(t.effectiveEffort(deep, 'bogus'), null, 'unknown effort falls back to Auto');
  assert.strictEqual(t.REAL_TEST_TIMEOUT_MS, 20000, 'hang guard is 20s');

  const home = fs.mkdtempSync(path.join(os.tmpdir(), 'styx-effort-'));
  const dir = path.join(home, '.claude');
  fs.mkdirSync(dir, { recursive: true });
  const file = path.join(dir, 'settings.json');
  fs.writeFileSync(file, JSON.stringify({
    model: 'claude-opus-5-5', effortLevel: 'high',
    env: { ANTHROPIC_BASE_URL: 'https://direct.example', ANTHROPIC_AUTH_TOKEN: 'dummy-token-value',
           CLAUDE_CODE_EFFORT_LEVEL: 'high' },
    modelSettings: { [deep]: { effortLevel: 'xhigh' } }
  }, null, 2) + '\n');
  // Auto + non-Anthropic clamps every known effort key.
  assert.strictEqual(t.applyClaudeModel(home, deep, 'http://127.0.0.1:20128',
    { effort: 'auto' }).ok, true);
  let after = JSON.parse(fs.readFileSync(file, 'utf8'));
  assert.strictEqual(after.env.CLAUDE_CODE_EFFORT_LEVEL, undefined, 'auto removes env effort');
  assert.strictEqual(after.effortLevel, undefined, 'auto clamps effortLevel for non-Anthropic');
  assert.strictEqual(after.modelSettings[deep].effortLevel, undefined,
    'auto clamps per-model effort');
  assert.strictEqual(after.env.ANTHROPIC_AUTH_TOKEN, 'dummy-token-value', 'token preserved');
  // Manual writes env + effortLevel; Auto on Anthropic keeps effortLevel.
  assert.strictEqual(t.applyClaudeModel(home, 'claude-opus-5-5', 'http://127.0.0.1:20128',
    { effort: 'low' }).ok, true);
  after = JSON.parse(fs.readFileSync(file, 'utf8'));
  assert.strictEqual(after.env.CLAUDE_CODE_EFFORT_LEVEL, 'low', 'manual effort written to env');
  assert.strictEqual(after.effortLevel, 'low');
  assert.strictEqual(t.applyClaudeEffort(home, 'claude-opus-5-5', 'auto').ok, true);
  after = JSON.parse(fs.readFileSync(file, 'utf8'));
  assert.strictEqual(after.env.CLAUDE_CODE_EFFORT_LEVEL, undefined);
  assert.strictEqual(after.effortLevel, 'low', 'auto on Anthropic leaves effortLevel alone');
  // Toggle-off restore puts the captured keys back, token untouched.
  assert.strictEqual(t.restoreClaudeSettings(home, {
    model: 'claude-opus-5-5', baseUrl: 'https://direct.example',
    effortLevel: 'high', envEffort: 'high'
  }).ok, true);
  after = JSON.parse(fs.readFileSync(file, 'utf8'));
  assert.strictEqual(after.model, 'claude-opus-5-5');
  assert.strictEqual(after.env.ANTHROPIC_BASE_URL, 'https://direct.example');
  assert.strictEqual(after.effortLevel, 'high');
  assert.strictEqual(after.env.CLAUDE_CODE_EFFORT_LEVEL, 'high');
  assert.strictEqual(after.env.ANTHROPIC_AUTH_TOKEN, 'dummy-token-value', 'token preserved on restore');
  assert.strictEqual(t.restoreClaudeSettings(home, null).ok, false, 'no backup, no restore');

  // Grouped picker: provider groups, healthy first, broken marked,
  // current model missing from the list marked stale.
  const groups = t.groupModels([
    { id: 'cmc/deepseek/deepseek-v4.1-flash', provider: 'cmc' },
    { id: 'cmc/deepseek/deepseek-chat', provider: 'cmc' },
    { id: 'claude-opus-5-5', provider: 'anthropic' }
  ], {
    'cmc/deepseek/deepseek-v4.1-flash': { ok: false, reason: 'cmc · x timed out after 20s' },
    'cmc/deepseek/deepseek-chat': { ok: true, ms: 42 }
  }, 'gone/model-x');
  const cmc = groups.find((g) => g.group === 'cmc');
  assert.strictEqual(cmc.items[0].id, 'cmc/deepseek/deepseek-chat', 'healthy first in group');
  assert.strictEqual(cmc.items[0].health, 'healthy');
  assert.strictEqual(cmc.items[1].health, 'broken');
  assert.ok(cmc.items[1].reason.includes('timed out'), 'broken carries its reason');
  const stale = groups.flatMap((g) => g.items).find((i) => i.id === 'gone/model-x');
  assert.strictEqual(stale.health, 'stale', 'current model absent from list is stale');
  assert.strictEqual(stale.current, true);

  // Real message test against a fake router: healthy, broken, hang.
  const http = require('http');
  const seen = [];
  const server = http.createServer((req, res) => {
    let body = '';
    req.on('data', (c) => { body += c; });
    req.on('end', () => {
      const parsed = JSON.parse(body || '{}');
      seen.push(parsed);
      res.setHeader('content-type', 'application/json');
      if (parsed.model === 'hang/model') { return; } // never answers
      if (parsed.model === 'broken/model') {
        res.statusCode = 401;
        res.end(JSON.stringify({ error: { message: 'invalid_api_key' } }));
        return;
      }
      res.end(JSON.stringify({ type: 'message', content: [{ type: 'text', text: 'Hi' }] }));
    });
  });
  await new Promise((r) => server.listen(0, '127.0.0.1', r));
  const port = server.address().port;
  try {
    const ok = await t.realTestModel('127.0.0.1', port, deep, 'auto');
    assert.strictEqual(ok.ok, true, ok.reason);
    assert.deepStrictEqual(seen[seen.length - 1], t.buildTestPayload(deep, 'auto'),
      'wire payload is the exact 1-token shape');
    const broken = await t.realTestModel('127.0.0.1', port, 'broken/model', 'auto');
    assert.strictEqual(broken.ok, false);
    assert.ok(broken.reason.includes('broken · broken/model') &&
      broken.reason.includes('401') && broken.reason.includes('invalid_api_key'),
      broken.reason);
    const hang = await t.realTestModel('127.0.0.1', port, 'hang/model', 'auto', 150);
    assert.strictEqual(hang.ok, false);
    assert.strictEqual(hang.timedOut, true);
    assert.ok(hang.reason.includes('hang · hang/model') &&
      hang.reason.includes('timed out'), hang.reason);
  } finally {
    server.closeAllConnections();
    await new Promise((r) => server.close(r));
  }
  console.log('router model fix checks passed');
}

/* Live registry lookup, only when asked: CI lint stays offline. Run
   with STYX_LIVE_REGISTRY=1 to prove the three npm products resolve. */
async function liveRegistryChecks() {
  if (!process.env.STYX_LIVE_REGISTRY) { return; }
  for (const pkg of ['styx-router', 'styx-harness', 'styxroom']) {
    const latest = await router._test.latestNpmVersion(null, pkg, true);
    assert.strictEqual(latest.live, true, pkg + ' registry answered live');
    assert.ok(/^\d+\.\d+\.\d+$/.test(latest.version), pkg + ' latest is a version: ' + latest.version);
    console.log('live registry: ' + pkg + '@' + latest.version);
  }
}

console.log('styx theme checks passed (' + cssCopies.length + ' dashboard copies)');
(async () => { await updateMachineChecks(); await routerModelChecks(); await liveRegistryChecks();
  console.log('styx panel checks passed'); })().catch((e) => { console.error(e); process.exit(1); });
