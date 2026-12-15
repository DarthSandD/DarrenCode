/**
 * Self-check for the SuperHive extension's Google Drive Sync section.
 *
 * The extension is loaded under a stubbed `vscode` module and a stubbed
 * `child_process`, so no real server, no real Google call, and no real
 * python run is needed. The Drive scripts are driven by canned outputs,
 * and the checks ask what the panel shows and which script calls the
 * extension made, in which order.
 *
 *   node scripts/test-superhive-extension-drive.mjs
 *
 * Exit code 0 means every check passed.
 */

'use strict';

const assert = require('assert');
const { EventEmitter } = require('events');
const fs = require('fs');
const os = require('os');
const path = require('path');
const Module = require('module');
const { newestExtensionDir } = require('./lib/bundled-extension');

const EXTENSION_DIR = newestExtensionDir('darrencode.darrencode-superhive-');
const EXTENSION = path.join(EXTENSION_DIR, 'extension.js');
const SOURCE_DIR = path.resolve(__dirname, '../extensions/superhive');
const CANONICAL_DRIVE_DIR = path.resolve(__dirname, 'superhive-drive-sync');
const REAL_CLIENT_ID = JSON.parse(
    fs.readFileSync(path.join(CANONICAL_DRIVE_DIR, 'drive_oauth_client.json'), 'utf8')
).client_id;

function check(name, condition, detail) {
    if (!condition) {
        throw new Error('FAIL: ' + name + (detail ? ' - ' + detail : ''));
    }
    console.log('PASS: ' + name);
}

function tick() {
    return new Promise((resolve) => setImmediate(resolve));
}

// ---------------------------------------------------------------------------
// Stubbed vscode.
// ---------------------------------------------------------------------------

const commands = new Map();
const openedUrls = [];
const providers = [];
const config = { host: '127.0.0.1', port: 8787 };

const vscodeStub = {
    workspace: {
        getConfiguration: () => ({
            get: (key) => config[key],
        }),
    },
    commands: {
        registerCommand: (id, fn) => { commands.set(id, fn); return { dispose() {} }; },
        executeCommand: () => Promise.resolve(),
    },
    window: {
        registerWebviewViewProvider: (viewType, provider) => {
            providers.push({ viewType, provider });
            return { dispose() {} };
        },
    },
    env: {
        openExternal: (uri) => { openedUrls.push(String(uri)); return Promise.resolve(); },
    },
    Uri: {
        parse: (value) => ({ toString: () => value, fsPath: value }),
        file: (value) => ({ toString: () => 'file://' + value, fsPath: value }),
        joinPath: (base, ...parts) => {
            const joined = [base.fsPath, ...parts].join('/');
            return { toString: () => 'file://' + joined, fsPath: joined };
        },
    },
};

// ---------------------------------------------------------------------------
// Stubbed child_process. The test drives it through `stub`.
// ---------------------------------------------------------------------------

const stub = {
    // whoami: 'signed-in' | 'not-signed-in' | 'error'
    whoami: 'signed-in',
    // list: 'one-backup' | 'none'
    list: 'one-backup',
    // restore: 'ok' | 'server-running' | 'fail'
    restore: 'ok',
    // export: 'ok' | 'fail'
    export: 'ok',
    calls: [],
    spawnChild: null,
};

const WHOAMI_SIGNED_IN = JSON.stringify({
    signed_in: true, email: 'darren@example.com', display_name: 'Darren',
});
const WHOAMI_NOT_SIGNED_IN = JSON.stringify({
    signed_in: false, reason: 'no credentials file. Run: python3 drive_auth.py signin',
});
const LIST_ONE_BACKUP = JSON.stringify([{
    id: 'id-new', name: 'styxroom-backup-phone-20261207.tar.gz',
    size: '12345', createdTime: '2026-12-07T04:00:00.000Z',
}]);

function routeExecFile(file, args) {
    const script = path.basename(args[0]);
    const rest = args.slice(1);
    if (script === 'drive_auth.py' && rest[0] === 'whoami') {
        if (stub.whoami === 'signed-in') {
            return { code: 0, stdout: WHOAMI_SIGNED_IN + '\n', stderr: '' };
        }
        if (stub.whoami === 'not-signed-in') {
            return { code: 0, stdout: WHOAMI_NOT_SIGNED_IN + '\n', stderr: '' };
        }
        return { code: 0, stdout: JSON.stringify({ signed_in: false, reason: 'Drive is down' }) + '\n', stderr: '' };
    }
    if (script === 'drive_sync.py' && rest[0] === 'list') {
        return { code: 0, stdout: (stub.list === 'one-backup' ? LIST_ONE_BACKUP : '[]') + '\n', stderr: '' };
    }
    if (script === 'superhive_backup.py' && rest[0] === 'export') {
        if (stub.export === 'fail') {
            return { code: 1, stdout: '', stderr: 'state dir not found: /home/darren/.styxroom\nNothing to back up.' };
        }
        return { code: 0, stdout: 'exported styxroom-backup-phone-20261207.tar.gz\n  files: 3, archive bytes: 12345\n', stderr: '' };
    }
    if (script === 'drive_sync.py' && rest[0] === 'upload') {
        return { code: 0, stdout: 'uploaded styxroom-backup-phone-20261207.tar.gz (12345 bytes) to Drive folder \'DarrenCode SuperHive\'\n', stderr: '' };
    }
    if (script === 'drive_sync.py' && rest[0] === 'download') {
        return { code: 0, stdout: 'downloaded styxroom-backup-phone-20261207.tar.gz (12345 bytes) to /tmp/restore-latest.tar.gz\n', stderr: '' };
    }
    if (script === 'superhive_backup.py' && rest[0] === 'verify') {
        return { code: 0, stdout: 'archive OK: /tmp/restore-latest.tar.gz\n', stderr: '' };
    }
    if (script === 'superhive_backup.py' && rest[0] === 'restore') {
        if (stub.restore === 'server-running') {
            return { code: 1, stdout: '', stderr: 'StyxRoom is still answering on 127.0.0.1:8787.\nStop it first (styx stop, or stop the app), then run restore again.' };
        }
        if (stub.restore === 'fail') {
            return { code: 1, stdout: '', stderr: 'restore failed: archive is corrupt' };
        }
        return { code: 0, stdout: 'restored\n', stderr: '' };
    }
    return { code: 1, stdout: '', stderr: 'unexpected script call: ' + script + ' ' + rest.join(' ') };
}

class FakeChild extends EventEmitter {
    constructor() {
        super();
        this.stdout = new EventEmitter();
        this.stderr = new EventEmitter();
        this.killed = false;
    }
    kill() {
        this.killed = true;
        this.emit('close', null);
    }
}

const childProcessStub = {
    execFile: (file, args, options, callback) => {
        if (typeof options === 'function') {
            callback = options;
            options = {};
        }
        stub.calls.push({ file, args: args.slice(), cwd: options && options.cwd });
        const result = routeExecFile(file, args);
        setImmediate(() => {
            if (result.code === 0) {
                callback(null, result.stdout, result.stderr);
            } else {
                const error = new Error('Command failed');
                error.code = result.code;
                callback(error, result.stdout, result.stderr);
            }
        });
        return new EventEmitter();
    },
    spawn: (file, args, options) => {
        stub.calls.push({ file, args: args.slice(), cwd: options && options.cwd });
        const child = new FakeChild();
        stub.spawnChild = child;
        return child;
    },
};

const originalLoad = Module._load;
Module._load = function (request, parent, isMain) {
    if (request === 'vscode') {
        return vscodeStub;
    }
    if (request === 'child_process') {
        return childProcessStub;
    }
    return originalLoad.call(this, request, parent, isMain);
};

// ---------------------------------------------------------------------------
// Fake webview.
// ---------------------------------------------------------------------------

function makeView() {
    const posted = [];
    let messageHandler = null;
    const view = {
        visible: false,
        webview: {
            options: {},
            html: '',
            cspSource: 'vscode-resource:',
            asWebviewUri: (uri) => uri,
            onDidReceiveMessage: (fn) => { messageHandler = fn; },
            postMessage: (message) => { posted.push(message); },
        },
        onDidDispose: () => {},
        onDidChangeVisibility: () => {},
    };
    return {
        view,
        posted,
        send: (message) => { messageHandler(message); },
        // The panel protocol is one dashboard state message: room.driveStatus
        // carries the structured Drive status, room.driveResult the last
        // action's result line.
        driveMessages: () => posted.filter((m) => m.command === 'state'),
        lastDriveStatus: () => {
            const list = posted.filter((m) => m.command === 'state' && m.state.room.driveStatus);
            const last = list[list.length - 1];
            return last ? last.state.room.driveStatus : undefined;
        },
        lastDriveResult: () => {
            const list = posted.filter((m) => m.command === 'state');
            const last = list[list.length - 1];
            return last ? last.state.room.driveResult : undefined;
        },
        lastResultText: () => {
            const list = posted.filter((m) => m.command === 'state');
            const last = list[list.length - 1];
            return last ? last.state.room.driveResult : undefined;
        },
    };
}

async function flush() {
    for (let i = 0; i < 10; i++) {
        await tick();
    }
}

// ---------------------------------------------------------------------------
// Checks.
// ---------------------------------------------------------------------------

async function main() {
    const extension = require(EXTENSION);
    const context = { extensionPath: EXTENSION_DIR, extensionUri: vscodeStub.Uri.file(EXTENSION_DIR), subscriptions: [] };
    extension.activate(context);

    check('activation registers the room view provider',
        providers.length === 1 && providers[0].viewType === 'superhive.room');
    for (const id of ['darrencode.superhive.open', 'darrencode.superhive.refresh',
        'darrencode.superhive.driveSignin', 'darrencode.superhive.driveBackup',
        'darrencode.superhive.driveRestore', 'darrencode.superhive.driveRefresh']) {
        check('activation registers command ' + id, commands.has(id));
    }

    const provider = providers[0].provider;
    const fake = makeView();
    provider.resolveWebviewView(fake.view);

    // Room probe still works (server down on this machine).
    await provider.refresh();
    await flush();
    const roomStatus = fake.posted.filter((m) => m.command === 'state');
    check('room refresh posts a status message', roomStatus.length >= 1);
    check('room refresh reports the server down here',
        roomStatus[roomStatus.length - 1].state.room.running === false);

    // Drive status: signed in, one backup.
    stub.whoami = 'signed-in';
    stub.list = 'one-backup';
    await provider.refreshDrive();
    await flush();
    let drive = fake.lastDriveStatus();
    check('drive status shows signed in as the account',
        drive && drive.signedIn === true && drive.email === 'darren@example.com',
        JSON.stringify(drive));
    check('drive status shows the last backup',
        drive && drive.lastBackup && drive.lastBackup.name === 'styxroom-backup-phone-20261207.tar.gz'
        && drive.lastBackup.createdTime === '2026-12-07T04:00:00.000Z',
        JSON.stringify(drive));

    // Drive status: not signed in.
    stub.whoami = 'not-signed-in';
    await provider.refreshDrive();
    await flush();
    drive = fake.lastDriveStatus();
    check('drive status shows not signed in',
        drive && drive.signedIn === false && drive.email === '',
        JSON.stringify(drive));

    // Drive status: no backups yet.
    stub.whoami = 'signed-in';
    stub.list = 'none';
    await provider.refreshDrive();
    await flush();
    drive = fake.lastDriveStatus();
    check('drive status shows no backup yet',
        drive && drive.signedIn === true && drive.lastBackup === null,
        JSON.stringify(drive));

    // Sign-in: the URL opens in the browser with the real client ID.
    stub.whoami = 'signed-in';
    stub.list = 'one-backup';
    stub.calls.length = 0;
    openedUrls.length = 0;
    const signinPromise = provider.driveSignin();
    await flush();
    const child = stub.spawnChild;
    check('sign-in spawns drive_auth.py signin', !!child
        && stub.calls.some((c) => path.basename(c.args[0]) === 'drive_auth.py' && c.args[1] === 'signin'));
    const signinUrl = 'https://accounts.google.com/o/oauth2/v2/auth?client_id=' + REAL_CLIENT_ID
        + '&redirect_uri=http%3A%2F%2F127.0.0.1%3A12345&scope=https%3A%2F%2Fwww.googleapis.com%2Fauth%2Fdrive.file&response_type=code';
    child.stdout.emit('data', 'Sign in with Google at this link:\n' + signinUrl + '\n');
    await flush();
    check('sign-in opens the Google link in the browser',
        openedUrls.length === 1 && openedUrls[0] === signinUrl,
        openedUrls.join(', '));
    check('sign-in URL carries the real client ID', openedUrls[0].includes(REAL_CLIENT_ID));
    child.emit('close', 0);
    await signinPromise;
    await flush();
    check('sign-in reports success',
        /Signed in/.test(fake.lastResultText() || ''),
        JSON.stringify(fake.lastDriveStatus()));

    // Backup: export then upload, in order.
    stub.calls.length = 0;
    stub.export = 'ok';
    await provider.driveAction('backup');
    await flush();
    // The sign-in's trailing status refresh runs concurrently, so its
    // whoami and list calls interleave here. The backup's own calls are
    // the export and the upload, in that order.
    const backupCalls = stub.calls
        .map((c) => path.basename(c.args[0]) + ' ' + c.args[1])
        .filter((c) => c === 'superhive_backup.py export' || c === 'drive_sync.py upload');
    check('backup calls export then upload',
        backupCalls.length === 2
        && backupCalls[0] === 'superhive_backup.py export'
        && backupCalls[1] === 'drive_sync.py upload',
        backupCalls.join(' | '));
    check('backup reports the uploaded archive',
        /Backed up to Drive: styxroom-backup-phone-20261207\.tar\.gz/.test(fake.lastResultText() || ''),
        JSON.stringify(fake.lastDriveStatus()));

    // Backup export failure.
    stub.calls.length = 0;
    stub.export = 'fail';
    await provider.driveAction('backup');
    await flush();
    check('backup export failure names the backup',
        /^Backup failed:/.test(fake.lastResultText() || ''),
        JSON.stringify(fake.lastDriveStatus()));
    stub.export = 'ok';

    // Restore: download, verify, restore, in order.
    stub.calls.length = 0;
    stub.restore = 'ok';
    await provider.driveAction('restore');
    await flush();
    // Same interleaving as the backup check: only the restore's own
    // calls are asserted, in order.
    const restoreCalls = stub.calls
        .map((c) => path.basename(c.args[0]) + ' ' + c.args[1])
        .filter((c) => c === 'drive_sync.py download'
            || c === 'superhive_backup.py verify'
            || c === 'superhive_backup.py restore');
    check('restore calls download, verify, restore in order',
        restoreCalls.length === 3
        && restoreCalls[0] === 'drive_sync.py download'
        && restoreCalls[1] === 'superhive_backup.py verify'
        && restoreCalls[2] === 'superhive_backup.py restore',
        restoreCalls.join(' | '));
    check('restore reports success',
        /Restored from Drive/.test(fake.lastResultText() || ''),
        JSON.stringify(fake.lastDriveStatus()));

    // Restore refused while the server runs.
    stub.calls.length = 0;
    stub.restore = 'server-running';
    await provider.driveAction('restore');
    await flush();
    check('restore refused while the server runs says to stop it first',
        /Stop it first/.test(fake.lastResultText() || ''),
        JSON.stringify(fake.lastDriveStatus()));
    stub.restore = 'ok';

    // Bundled scripts are byte-identical to the canonical copies.
    for (const name of ['drive_auth.py', 'drive_sync.py', 'superhive_backup.py', 'drive_oauth_client.json']) {
        const bundled = fs.readFileSync(path.join(EXTENSION_DIR, 'scripts', name));
        const canonical = fs.readFileSync(path.join(CANONICAL_DRIVE_DIR, name));
        check('bundled script ' + name + ' is byte-identical to the canonical copy',
            bundled.equals(canonical));
    }

    // No em-dash in user-facing strings.
    for (const file of ['extension.js', 'package.json', 'README.md']) {
        const text = fs.readFileSync(path.join(SOURCE_DIR, file), 'utf8');
        check('no em-dash in ' + file, !text.includes('\u2014'));
    }

    // The bundled scripts match the source extension, not just the canonical dir.
    for (const name of ['drive_auth.py', 'drive_sync.py', 'superhive_backup.py', 'drive_oauth_client.json']) {
        const inAssets = fs.readFileSync(path.join(EXTENSION_DIR, 'scripts', name));
        const inSource = fs.readFileSync(path.join(SOURCE_DIR, 'scripts', name));
        check('assets copy of ' + name + ' matches the source extension',
            inAssets.equals(inSource));
    }

    console.log('all SuperHive Drive UI checks passed');
    return 0;
}

main().then(
    (code) => process.exit(code),
    (error) => { console.error(error.message); process.exit(1); },
);
