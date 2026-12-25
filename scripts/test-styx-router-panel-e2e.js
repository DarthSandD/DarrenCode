'use strict';
/* End-to-end simulation of the Styx Router panel messages, with a fake
   router on loopback, a mock VS Code API, and a throwaway HOME holding
   a dummy token. Drives the exact taps Darren makes: ready, Change
   model (quick pick, then custom id), Test, Update all (double-tap),
   invalid settings.json, router down. Any error anywhere fails. */
const assert = require('assert');
const fs = require('fs');
const http = require('http');
const Module = require('module');
const os = require('os');
const path = require('path');

const home = fs.mkdtempSync(path.join(os.tmpdir(), 'styx-panel-e2e-'));
process.env.HOME = home;
fs.mkdirSync(path.join(home, '.claude'), { recursive: true });
const settingsFile = path.join(home, '.claude', 'settings.json');
fs.writeFileSync(settingsFile, JSON.stringify({
  model: 'model-a',
  env: { ANTHROPIC_BASE_URL: 'http://127.0.0.1:20128', ANTHROPIC_AUTH_TOKEN: 'dummy-token-value' },
  permissions: { allow: ['Bash(ls)'] }
}, null, 2) + '\n');
for (const pkg of ['styx-router', 'styx-harness', 'styxroom']) {
  const dir = path.join(home, '.local', 'lib', 'node_modules', pkg);
  fs.mkdirSync(dir, { recursive: true });
  fs.writeFileSync(path.join(dir, 'package.json'),
    JSON.stringify({ name: pkg, version: '99.0.0' }));
}

const server = http.createServer((req, res) => {
  res.setHeader('content-type', 'application/json');
  if (req.url === '/v1/models') {
    res.end(JSON.stringify({ data: [
      { id: 'model-a', owned_by: 'provider-one' }, { id: 'model-b', owned_by: 'provider-two' }
    ] }));
  } else if (req.url === '/api/version') {
    res.end(JSON.stringify({ version: '99.0.0' }));
  } else {
    res.end(JSON.stringify({ ok: true }));
  }
});

let provider = null;
let messageHandler = null;
const posted = [];
const infoMessages = [];
let quickPickItems = null;
let quickPickChoice = null;
let inputBoxValue = null;
let openedSettings = false;
let routerPort = 20128;

const vscodeMock = {
  Uri: {
    joinPath: (...parts) => parts.join('/'),
    parse: (u) => u,
    file: (p) => p
  },
  workspace: {
    workspaceFolders: [],
    getConfiguration: () => ({ get: (k) => (k === 'port' ? routerPort : '127.0.0.1') }),
    openTextDocument: async (uri) => { openedSettings = uri === settingsFile; return {}; }
  },
  window: {
    registerWebviewViewProvider: (type, p) => { provider = p; return { dispose() {} }; },
    showQuickPick: async (items) => { quickPickItems = items; return quickPickChoice(items); },
    showInputBox: async () => inputBoxValue,
    showInformationMessage: async (msg) => { infoMessages.push(msg); return undefined; },
    showWarningMessage: async (msg) => { infoMessages.push('warn: ' + msg); return undefined; },
    showTextDocument: async () => {},
    createTerminal: () => ({ show() {}, sendText() {} })
  },
  commands: {
    registerCommand: () => ({ dispose() {} }),
    executeCommand: async () => {}
  },
  env: { openExternal: async () => true },
  l10n: { t: (s, arg) => s.replace('{0}', arg) }
};
const originalLoad = Module._load;
Module._load = function (request, parent, isMain) {
  if (request === 'vscode') { return vscodeMock; }
  return originalLoad.apply(this, arguments);
};

const errors = [];
process.on('unhandledRejection', (e) => errors.push(e));

function lastState() {
  const states = posted.filter((m) => m.command === 'state');
  assert.ok(states.length, 'panel pushed state');
  return states[states.length - 1].state;
}
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
async function send(msg) {
  await messageHandler(msg);
  await sleep(30);
}

async function main() {
  await new Promise((r) => server.listen(0, '127.0.0.1', r));
  routerPort = server.address().port;
  const ext = require(path.join(__dirname, '..', 'extensions', 'styx-router', 'extension.js'));
  const globalState = new Map();
  ext.activate({
    extensionUri: 'ext',
    subscriptions: [],
    globalState: {
      get: (k) => globalState.get(k),
      update: (k, v) => { globalState.set(k, v); }
    }
  });
  assert.ok(provider, 'view provider registered');
  const view = {
    visible: true,
    webview: {
      options: null, html: '', cspSource: 'mock',
      asWebviewUri: (u) => u,
      onDidReceiveMessage: (fn) => { messageHandler = fn; },
      postMessage: (m) => { posted.push(m); }
    },
    onDidChangeVisibility: () => {},
    onDidDispose: () => {}
  };
  provider.resolveWebviewView(view);
  assert.ok(!view.webview.html.includes('subtitle'), 'boot html carries no subtitle');
  await sleep(50);

  // Ready: sections render from live state, current model shown.
  await send({ command: 'ready' });
  let state = lastState();
  assert.strictEqual(state.router.running, true);
  assert.strictEqual(state.claude.model, 'model-a');
  assert.strictEqual(state.claude.canChange, true);
  assert.strictEqual(state.products.length, 5, 'all five products listed');
  assert.deepStrictEqual(state.products.map((p) => p.name),
    ['Styx Router', 'Styx Harness', 'Styx Room', 'Styx Skills', 'Styx Stack']);
  assert.strictEqual(state.products[3].status, 'bundled');
  assert.strictEqual(state.products[4].status, 'bundled');
  assert.ok(!JSON.stringify(state).includes('dummy-token-value'),
    'panel state never carries the token');

  // Change model: quick pick from /v1/models, current ticked, custom last.
  quickPickChoice = (items) => items.find((i) => i.modelId === 'model-b');
  await send({ command: 'change-model' });
  assert.ok(quickPickItems[0].label.includes('$(check)'), 'current model ticked in quick pick');
  assert.strictEqual(quickPickItems[quickPickItems.length - 1].label, 'Custom model id…');
  let settings = JSON.parse(fs.readFileSync(settingsFile, 'utf8'));
  assert.strictEqual(settings.model, 'model-b', 'pick applied immediately');
  assert.strictEqual(settings.env.ANTHROPIC_BASE_URL, 'http://127.0.0.1:' + routerPort);
  assert.strictEqual(settings.env.ANTHROPIC_AUTH_TOKEN, 'dummy-token-value', 'token preserved');
  assert.deepStrictEqual(settings.permissions, { allow: ['Bash(ls)'] }, 'other fields preserved');
  assert.ok(fs.existsSync(settingsFile + '.bak'), 'backup kept');
  state = lastState();
  assert.strictEqual(state.claude.model, 'model-b');
  assert.strictEqual(state.claude.savedModel, 'model-b');

  // Test: free /v1/models probe, pass line with ms.
  await send({ command: 'test-connection' });
  state = lastState();
  assert.strictEqual(state.router.testOk, true);
  assert.ok(/Test passed · \/v1\/models answered 200 in \d+ ms/.test(state.router.testResult),
    state.router.testResult);

  // Custom model id through the input box.
  quickPickChoice = (items) => items[items.length - 1];
  inputBoxValue = 'custom-model-x';
  await send({ command: 'change-model' });
  settings = JSON.parse(fs.readFileSync(settingsFile, 'utf8'));
  assert.strictEqual(settings.model, 'custom-model-x');

  // Update all, double-tapped: one run, plain summary, no install
  // (seeded installs are newer than any live latest).
  await Promise.all([messageHandler({ command: 'update-all' }),
                     messageHandler({ command: 'update-all' })]);
  await sleep(50);
  state = lastState();
  assert.strictEqual(state.update.running, false);
  assert.ok(state.update.summary.length > 0, 'update summary shown: ' + state.update.summary);

  // Invalid settings.json: nothing overwritten, error + open offered.
  fs.writeFileSync(settingsFile, '{broken');
  quickPickChoice = (items) => items.find((i) => i.modelId === 'model-a');
  await send({ command: 'change-model' });
  assert.strictEqual(fs.readFileSync(settingsFile, 'utf8'), '{broken',
    'invalid JSON never overwritten');
  state = lastState();
  assert.strictEqual(state.claude.valid, false);
  assert.ok(state.claude.error.includes('not valid JSON'), state.claude.error);
  await send({ command: 'open-settings' });
  assert.strictEqual(openedSettings, true, 'Open settings.json opens the file');

  // Router down: Change disabled with a reason, current model stands.
  fs.writeFileSync(settingsFile, JSON.stringify({ model: 'model-a', env: {} }) + '\n');
  await new Promise((r) => server.close(r));
  await send({ command: 'refresh' });
  state = lastState();
  assert.strictEqual(state.router.running, false);
  assert.strictEqual(state.claude.model, 'model-a', 'current model still shown');
  assert.strictEqual(state.claude.canChange, false);
  assert.ok(state.claude.changeReason.includes('Router is down'), state.claude.changeReason);
  await send({ command: 'test-connection' });
  state = lastState();
  assert.strictEqual(state.router.testOk, false);
  assert.ok(state.router.testResult.includes('no answer'), state.router.testResult);

  provider.stopTimer();
  assert.deepStrictEqual(errors, [], 'zero unhandled errors: ' + errors.join('; '));
  console.log('styx router panel e2e simulation passed (zero errors)');
}

main().catch((e) => { console.error(e); process.exit(1); });
