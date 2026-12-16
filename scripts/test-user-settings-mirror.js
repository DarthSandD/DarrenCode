'use strict';

// Execute the injected user-settings mirror script against a fake
// IndexedDB and bridge: mirror-out sends the settings documents, seed-in
// writes the files back and reloads once when the store is empty or a
// restore is pending, and neither direction fires when it should not.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const source = fs.readFileSync(
    path.join(__dirname, '../android/app/src/main/kotlin/com/darrencode/MainActivityPageScripts.kt'),
    'utf8');
const start = source.indexOf('internal fun MainActivity.injectUserSettingsMirror()');
assert.ok(start >= 0, 'injectUserSettingsMirror was not found');
const body = source.slice(start);
const script = body.split('"""')[1].replace("${'$'}", '$');

function fakeDb(entries) {
    const store = new Map(Object.entries(entries));
    return {
        store,
        objectStoreNames: { contains: name => name === 'vscode-userdata-store' },
        transaction() {
            const tx = {};
            tx.objectStore = () => ({
                getAllKeys() {
                    const req = { result: [...store.keys()] };
                    queueMicrotask(() => req.onsuccess());
                    return req;
                },
                getAll() {
                    const req = { result: [...store.values()] };
                    queueMicrotask(() => req.onsuccess());
                    return req;
                },
                put(value, key) { store.set(key, value); },
            });
            queueMicrotask(() => tx.oncomplete && tx.oncomplete());
            return tx;
        },
    };
}

async function run({ idb = {}, files = {}, restorePending = false } = {}) {
    const db = fakeDb(idb);
    const calls = { mirrored: [], confirmed: 0, reloads: 0 };
    const session = new Map();
    const sandbox = {
        console,
        setInterval: () => 0,
        TextEncoder, TextDecoder,
        indexedDB: {
            open() {
                const req = { result: db };
                queueMicrotask(() => req.onsuccess());
                return req;
            },
        },
        sessionStorage: {
            getItem: key => session.get(key) ?? null,
            setItem: (key, value) => session.set(key, value),
        },
        document: { addEventListener() {}, visibilityState: 'visible' },
        location: { reload: () => { calls.reloads++; } },
        AndroidBridge: {
            getUserSettingsFiles: () => JSON.stringify({ files, restorePending }),
            mirrorUserSettings: (token, snapshot) => {
                assert.equal(token, 'tok');
                calls.mirrored.push(JSON.parse(snapshot));
                return true;
            },
            confirmUserSettingsSeeded: () => { calls.confirmed++; return true; },
        },
    };
    sandbox.window = sandbox;
    sandbox.window.__darrencode = { authToken: 'tok' };
    sandbox.addEventListener = () => {};
    vm.runInNewContext(script, sandbox);
    await new Promise(resolve => setTimeout(resolve, 20));
    return { db, calls };
}

(async () => {
    const encoder = new TextEncoder();

    // Mirror-out: documents sent, other store entries left behind.
    {
        const { calls } = await run({
            idb: {
                '/User/settings.json': encoder.encode('{"editor.fontSize": 15}'),
                '/User/keybindings.json': '[]',
                '/User/snippets/kotlin.json': encoder.encode('{"log": {}}'),
                '/User/globalStorage/state.vscdb': encoder.encode('nope'),
            },
        });
        assert.equal(calls.reloads, 0);
        assert.deepEqual(calls.mirrored, [{
            '/User/settings.json': '{"editor.fontSize": 15}',
            '/User/keybindings.json': '[]',
            '/User/snippets/kotlin.json': '{"log": {}}',
        }]);
    }

    // Seed-in: empty store, files present, written back and one reload.
    {
        const { db, calls } = await run({
            files: { '/User/settings.json': '{"workbench.colorTheme": "Default Dark+"}' },
        });
        assert.equal(calls.reloads, 1);
        assert.equal(calls.confirmed, 1);
        assert.equal(
            new TextDecoder().decode(db.store.get('/User/settings.json')),
            '{"workbench.colorTheme": "Default Dark+"}');
        assert.deepEqual(calls.mirrored, []);
    }

    // Restore pending: files win over existing store content.
    {
        const { db, calls } = await run({
            idb: { '/User/settings.json': encoder.encode('{"old": true}') },
            files: { '/User/settings.json': '{"restored": true}' },
            restorePending: true,
        });
        assert.equal(calls.reloads, 1);
        assert.equal(
            new TextDecoder().decode(db.store.get('/User/settings.json')),
            '{"restored": true}');
    }

    // Steady state: store has settings, no restore, files differ.
    // Mirror-out wins and nothing reloads.
    {
        const { calls } = await run({
            idb: { '/User/settings.json': encoder.encode('{"current": true}') },
            files: { '/User/settings.json': '{"stale": true}' },
        });
        assert.equal(calls.reloads, 0);
        assert.deepEqual(calls.mirrored, [{ '/User/settings.json': '{"current": true}' }]);
    }

    console.log('ok: user settings mirror-out, seed-in, restore-pending and steady state');
})().catch(error => {
    console.error(error);
    process.exit(1);
});
