'use strict';

const vscode = require('vscode');
const net = require('net');
const http = require('http');
const crypto = require('crypto');
const cp = require('child_process');
const fs = require('fs');
const os = require('os');
const path = require('path');

// The Hive Server this phone hosts, started by android/app/src/main/assets/
// server.js on first run: `cli start --port 8787 --host 127.0.0.1 --no-open`.
// 8787 is StyxRoom 0.1.0's own default port, and 127.0.0.1 is the address the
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
const COMMAND_OPEN = 'darrencode.superhive.open';
const COMMAND_REFRESH = 'darrencode.superhive.refresh';
const COMMAND_DRIVE_SIGNIN = 'darrencode.superhive.driveSignin';
const COMMAND_DRIVE_BACKUP = 'darrencode.superhive.driveBackup';
const COMMAND_DRIVE_RESTORE = 'darrencode.superhive.driveRestore';
const COMMAND_DRIVE_REFRESH = 'darrencode.superhive.driveRefresh';
const COMMAND_STOP = 'darrencode.superhive.stop';
const COMMAND_START = 'darrencode.superhive.start';

// Drive sync: the Python scripts ship inside this extension, under scripts/,
// and run with the phone's python3. They are copies of the canonical files
// in scripts/superhive-drive-sync/ and must stay byte-identical to them:
// the extension is the copy that actually runs on the phone, so a drift
// between the two is a live bug, not a stale comment. drive_auth.py signs
// in with Google (one tap, PKCE, loopback callback), drive_sync.py uploads,
// lists, and downloads snapshots in the DarrenCode SuperHive Drive folder,
// and superhive_backup.py exports, verifies, and restores the ~/.styxroom
// snapshot. The refresh token lives at ~/.config/darrencode/
// drive-credentials.json, mode 0600, app-private storage, and everything
// stays loopback only.
const DRIVE_SCRIPTS_DIRNAME = 'scripts';
const DRIVE_SIGNIN_TIMEOUT_MS = 320000;
const DRIVE_COMMAND_TIMEOUT_MS = 120000;
const DRIVE_RESTORE_FILENAME = 'restore-latest.tar.gz';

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
 * Stop/start control surface for the StyxRoom child (Finding 1, fixes 1/5).
 *
 * server.js (android/app/src/main/assets/server.js) owns the child and
 * writes its state under ~/.darrencode/child-control/:
 *   styxroom.state.json  {name, port, pid, running, paused, updatedAt}
 *   styxroom.paused      empty marker; while present, the watcher in
 *                        server.js never respawns the child
 *   styxroom.start       empty request file; server.js polls every 2s,
 *                        deletes it, and respawns the child through the
 *                        same spawn function when not paused and the
 *                        port is free.
 * This extension never kills by port or by process name: it reads the pid
 * from the state file server.js wrote, so it can only stop the child
 * server.js spawned. Stopping always creates the paused marker FIRST, so
 * the watcher cannot respawn the child mid-restore; starting deletes the
 * marker and then files the start request.
 */
const CHILD_CONTROL_DIR = path.join(os.homedir(), '.darrencode', 'child-control');
const CHILD_STOP_TIMEOUT_MS = 15000;
const CHILD_START_TIMEOUT_MS = 30000;
const CHILD_KILL_GRACE_MS = 5000;

function childControlPath(name) {
    return path.join(CHILD_CONTROL_DIR, 'styxroom.' + name);
}

function readStyxRoomState() {
    try {
        return JSON.parse(fs.readFileSync(childControlPath('state.json'), 'utf8'));
    } catch (e) {
        return null;
    }
}

function childControlPaused() {
    return fs.existsSync(childControlPath('paused'));
}

function setChildControlPaused(paused) {
    fs.mkdirSync(CHILD_CONTROL_DIR, { recursive: true });
    if (paused) {
        fs.writeFileSync(childControlPath('paused'), '');
    } else {
        try { fs.unlinkSync(childControlPath('paused')); } catch (e) { /* already clear */ }
    }
}

function requestChildStart() {
    fs.mkdirSync(CHILD_CONTROL_DIR, { recursive: true });
    fs.writeFileSync(childControlPath('start'), '');
}

function sleep(ms) {
    return new Promise((resolve) => setTimeout(resolve, ms));
}

async function waitForPortQuiet(timeoutMs) {
    const deadline = Date.now() + timeoutMs;
    while (Date.now() < deadline) {
        const status = await probeServer();
        if (!status.running && !status.starting) return true;
        await sleep(500);
    }
    return false;
}

async function waitForServerRunning(timeoutMs) {
    const deadline = Date.now() + timeoutMs;
    while (Date.now() < deadline) {
        const status = await probeServer();
        if (status.running) return true;
        await sleep(500);
    }
    return false;
}

/**
 * Stops the StyxRoom child server.js spawned, for a Drive restore.
 *
 * Pauses the watcher first, then SIGTERMs the pid from the state file
 * (SIGKILL if it is still answering after the grace period). Returns
 * ok:false when the child will not stop, in which case restore is not
 * attempted; the caller clears the paused marker so the watcher is not
 * left suppressing a live child.
 */
async function stopStyxRoomChild() {
    const state = readStyxRoomState();
    setChildControlPaused(true);
    if (!state || typeof state.pid !== 'number') {
        const status = await probeServer();
        if (!status.running && !status.starting) {
            return { ok: true, text: 'StyxRoom was not running.' };
        }
        return { ok: false, text: 'Could not find the StyxRoom process to stop (no state file). Stop the app and try again.' };
    }
    try { process.kill(state.pid, 'SIGTERM'); } catch (e) { /* already gone */ }
    let quiet = await waitForPortQuiet(CHILD_KILL_GRACE_MS);
    if (!quiet) {
        try { process.kill(state.pid, 'SIGKILL'); } catch (e) { /* already gone */ }
        quiet = await waitForPortQuiet(CHILD_STOP_TIMEOUT_MS - CHILD_KILL_GRACE_MS);
    }
    if (!quiet) {
        return { ok: false, text: 'StyxRoom did not stop. It is still answering; restore was not attempted.' };
    }
    return { ok: true, text: 'StyxRoom stopped.' };
}

/**
 * Restarts the StyxRoom child through server.js: clears the paused
 * marker, files a start request, and waits for /health to answer.
 */
async function startStyxRoomChild() {
    setChildControlPaused(false);
    requestChildStart();
    const up = await waitForServerRunning(CHILD_START_TIMEOUT_MS);
    if (!up) {
        return { ok: false, text: 'StyxRoom did not come back after restore. Reopen the editor to start it.' };
    }
    return { ok: true, text: 'StyxRoom restarted.' };
}

/**
 * Where the Drive scripts live, and where the token and backups live.
 *
 * The scripts ship inside this extension, so they are found from the
 * extension's own install path, not from a guessed app directory: the
 * extension is extracted to home/.darrencode/extensions, and its scripts/
 * folder travels with it. The token and the backups live under the home
 * directory the app's Linux layer uses, which is the same home the Python
 * scripts see through expanduser("~"), so the paths agree.
 */
function driveScriptsDir(context) {
    return path.join(context.extensionPath, DRIVE_SCRIPTS_DIRNAME);
}

function driveCredentialsFile() {
    return path.join(os.homedir(), '.config', 'darrencode', 'drive-credentials.json');
}

function driveClientConfig(context) {
    return path.join(driveScriptsDir(context), 'drive_oauth_client.json');
}

function driveBackupDir() {
    return path.join(os.homedir(), '.styxroom-backups');
}

/**
 * The last two non-empty lines of a command's output, capped for the panel.
 *
 * Script output is terse by design, so the tail is the error. A long
 * traceback is cut to its last lines rather than pasted whole, so the
 * status line stays readable on a phone.
 */
function lastLines(result) {
    const text = ((result.stdout || '') + '\n' + (result.stderr || '')).trim();
    if (!text) {
        return 'no output';
    }
    const lines = text.split('\n').filter((line) => line.trim() !== '');
    return lines.slice(-2).join(' ').slice(0, 300);
}

/**
 * The archive path from an export run.
 *
 * superhive_backup.py export prints "exported <path>" on its first line.
 * The path is relative to the backup directory when no --out is given, so
 * it is resolved against that directory here before it is handed to the
 * upload step.
 */
function parseExportedArchive(stdout, backupDir) {
    for (const line of (stdout || '').split('\n')) {
        const trimmed = line.trim();
        if (trimmed.startsWith('exported ')) {
            const printed = trimmed.slice('exported '.length).trim();
            if (!printed) {
                return null;
            }
            return path.isAbsolute(printed) ? printed : path.join(backupDir, printed);
        }
    }
    return null;
}

/**
 * Runs one Drive script and waits for it to finish.
 *
 * python3 is the phone's interpreter: server.js already spawns it for the
 * backup hook, so it is on the path in the app's environment. A non-zero
 * exit is a result, not a throw: the caller turns the tail of the output
 * into the panel's status line, so a failed upload reads as its reason
 * rather than a crash.
 */
function runDriveScript(context, script, args, options) {
    const scriptPath = path.join(driveScriptsDir(context), script);
    return new Promise((resolve) => {
        const child = cp.execFile('python3', [scriptPath, ...args], {
            cwd: (options && options.cwd) || driveScriptsDir(context),
            timeout: (options && options.timeout) || DRIVE_COMMAND_TIMEOUT_MS,
            maxBuffer: 4 * 1024 * 1024,
            windowsHide: true,
        }, (error, stdout, stderr) => {
            resolve({
                code: error ? (typeof error.code === 'number' ? error.code : 1) : 0,
                stdout: stdout || '',
                stderr: stderr || '',
                timedOut: !!(error && error.killed),
            });
        });
    });
}

/**
 * Runs the one-tap sign-in and opens the Google link in the browser.
 *
 * drive_auth.py signin blocks while it waits for the sign-in, up to 300
 * seconds, and prints the Google sign-in link to its stdout. This runner
 * streams that output so the link is opened as soon as it appears, through
 * vscode.env.openExternal, which is the reliable way to open a browser from
 * the editor on the phone. The script's own opener is left to do whatever
 * it does; the openExternal call is what the user actually taps through.
 * The loopback callback server runs inside the script, so the code is
 * caught and exchanged there, and the token is saved by the script at
 * 0600. This function only reports whether the child finished signed in.
 */
function runDriveSignin(context, onUrl) {
    const scriptPath = path.join(driveScriptsDir(context), 'drive_auth.py');
    return new Promise((resolve) => {
        let stdout = '';
        let stderr = '';
        let timedOut = false;
        let urlOpened = false;
        const child = cp.spawn('python3', [
            scriptPath, 'signin',
            '--client-config', driveClientConfig(context),
            '--credentials-file', driveCredentialsFile(),
        ], { cwd: driveScriptsDir(context) });
        const timer = setTimeout(() => {
            timedOut = true;
            child.kill();
        }, DRIVE_SIGNIN_TIMEOUT_MS);
        child.stdout.on('data', (chunk) => {
            stdout += chunk.toString();
            if (!urlOpened) {
                const match = stdout.match(/https:\/\/accounts\.google\.com\/o\/oauth2\/v2\/auth\S*/);
                if (match) {
                    urlOpened = true;
                    onUrl(match[0]);
                }
            }
        });
        child.stderr.on('data', (chunk) => { stderr += chunk.toString(); });
        child.on('error', (error) => {
            clearTimeout(timer);
            resolve({ code: 1, stdout, stderr: stderr + '\n' + error.message, timedOut });
        });
        child.on('close', (code) => {
            clearTimeout(timer);
            resolve({ code: code === null ? 1 : code, stdout, stderr, timedOut });
        });
    });
}

/**
 * The Drive status the panel shows: sign-in, account, last backup.
 *
 * whoami prints one JSON object, so the account comes from Drive itself,
 * not from a filename. list --json prints the backups newest first, so
 * the first entry is the last backup. A missing scripts folder is reported
 * plainly rather than probed: without the scripts there is nothing to run.
 * A whoami failure ends the check at once, since a backup list without a
 * sign-in would only repeat the same error.
 */
async function driveStatus(context) {
    const status = {
        signedIn: false,
        email: '',
        reason: '',
        lastBackup: null,
        scriptsMissing: false,
    };
    const dir = driveScriptsDir(context);
    for (const name of ['drive_auth.py', 'drive_sync.py', 'superhive_backup.py', 'drive_oauth_client.json']) {
        if (!fs.existsSync(path.join(dir, name))) {
            status.scriptsMissing = true;
            status.reason = 'Drive scripts are missing from this extension install.';
            return status;
        }
    }
    const whoami = await runDriveScript(context, 'drive_auth.py', [
        'whoami', '--credentials-file', driveCredentialsFile(),
    ]);
    let who = null;
    try {
        who = JSON.parse(whoami.stdout);
    } catch (e) {
        who = null;
    }
    if (!who || !who.signed_in) {
        status.reason = (who && who.reason) || 'Could not read the Drive sign-in status.';
        return status;
    }
    status.signedIn = true;
    status.email = who.email || '';
    const listed = await runDriveScript(context, 'drive_sync.py', [
        'list', '--json', '--credentials-file', driveCredentialsFile(),
    ]);
    let files = null;
    try {
        files = JSON.parse(listed.stdout);
    } catch (e) {
        files = null;
    }
    if (Array.isArray(files) && files.length > 0) {
        const newest = files[0];
        status.lastBackup = {
            name: newest.name || '',
            createdTime: newest.createdTime || '',
            size: newest.size || '',
        };
    }
    return status;
}

/**
 * Exports the ~/.styxroom snapshot and uploads it to Drive.
 *
 * The export runs in the backups directory, so the archive lands there,
 * then the upload sends that archive to the DarrenCode SuperHive folder.
 * Each step reports its own failure: an export failure names the export,
 * an upload failure names the upload, and neither leaves a half-uploaded
 * file behind, since the upload only starts after the export finished.
 */
async function driveBackup(context) {
    const backupDir = driveBackupDir();
    fs.mkdirSync(backupDir, { recursive: true });
    const exported = await runDriveScript(context, 'superhive_backup.py', ['export'], { cwd: backupDir });
    if (exported.code !== 0) {
        return { ok: false, text: 'Backup failed: ' + lastLines(exported) };
    }
    const archive = parseExportedArchive(exported.stdout, backupDir);
    if (!archive) {
        return { ok: false, text: 'Backup failed: the export did not name an archive.' };
    }
    const uploaded = await runDriveScript(context, 'drive_sync.py', [
        'upload', '--archive', archive, '--credentials-file', driveCredentialsFile(),
    ]);
    if (uploaded.code !== 0) {
        return { ok: false, text: 'Upload failed: ' + lastLines(uploaded) };
    }
    return { ok: true, text: 'Backed up to Drive: ' + path.basename(archive) };
}

/**
 * Downloads the newest Drive backup, verifies it, and restores it.
 *
 * A real stop-restore-start flow: the StyxRoom child is stopped first
 * (through the control surface in server.js, with the watcher paused so
 * it cannot respawn mid-restore), then download, verify, restore, then
 * the child is restarted through the same spawn path. The restore swaps
 * the backup into ~/.styxroom atomically, so a failure before the swap
 * leaves the live room untouched. Each step reports its progress to the
 * panel through onProgress. If local state is newer than the backup, the
 * restore refuses and the user is asked once, with a confirm dialog,
 * whether to replace it; only a yes re-runs restore with --force. A
 * failed step after the stop still restarts the child, so a failed
 * restore never leaves the room stopped.
 */
async function driveRestore(context, onProgress) {
    const report = (text) => { if (typeof onProgress === 'function') onProgress(text); };
    let childStopped = false;
    try {
        report('Restore step 1 of 5: stopping StyxRoom.');
        const stopped = await stopStyxRoomChild();
        if (!stopped.ok) {
            if (childControlPaused()) setChildControlPaused(false);
            return { ok: false, text: stopped.text };
        }
        childStopped = true;
        const backupDir = driveBackupDir();
        fs.mkdirSync(backupDir, { recursive: true });
        const outPath = path.join(backupDir, DRIVE_RESTORE_FILENAME);
        report('Restore step 2 of 5: downloading the newest backup from Drive.');
        const downloaded = await runDriveScript(context, 'drive_sync.py', [
            'download', '--out', outPath, '--credentials-file', driveCredentialsFile(),
        ]);
        if (downloaded.code !== 0) {
            return { ok: false, text: 'Download failed: ' + lastLines(downloaded) };
        }
        report('Restore step 3 of 5: verifying the backup.');
        const verified = await runDriveScript(context, 'superhive_backup.py', ['verify', '--archive', outPath]);
        if (verified.code !== 0) {
            return { ok: false, text: 'Verify failed: ' + lastLines(verified) };
        }
        report('Restore step 4 of 5: restoring into ~/.styxroom.');
        let restored = await runDriveScript(context, 'superhive_backup.py', ['restore', '--archive', outPath]);
        if (restored.code !== 0) {
            const text = lastLines(restored);
            if (/newer than this backup/i.test(text)) {
                const choice = await vscode.window.showWarningMessage(
                    vscode.l10n.t('Restore will replace newer local state'),
                    { modal: true },
                    vscode.l10n.t('Restore anyway'),
                    vscode.l10n.t('Cancel')
                );
                if (choice !== vscode.l10n.t('Restore anyway')) {
                    return { ok: false, text: 'Restore cancelled: local state is newer than the backup.' };
                }
                report('Restore step 4 of 5: restoring with --force (replacing newer local state).');
                restored = await runDriveScript(context, 'superhive_backup.py', ['restore', '--archive', outPath, '--force']);
                if (restored.code !== 0) {
                    return { ok: false, text: 'Restore failed: ' + lastLines(restored) };
                }
            } else if (/still answering/i.test(text)) {
                return { ok: false, text: 'StyxRoom is still running. ' + text };
            } else {
                return { ok: false, text: 'Restore failed: ' + text };
            }
        }
        report('Restore step 5 of 5: restarting StyxRoom.');
        const started = await startStyxRoomChild();
        childStopped = false;
        if (!started.ok) {
            return { ok: false, text: 'Restored from Drive, but ' + started.text };
        }
        return { ok: true, text: 'Restored from Drive. StyxRoom restarted with the restored room.' };
    } finally {
        if (childStopped) {
            try { await startStyxRoomChild(); } catch (e) { /* the step error above is the report */ }
        }
    }
}

/**
 * The room view: status and an Open button, and nothing else.
 *
 * This view deliberately does not frame the web UI. The Hive Server answers
 * every HTML response with `frame-ancestors 'none'` (measured in styxroom
 * 0.1.0, dist/server/index.js), so a browser refuses to show it inside any
 * iframe, including a VS Code webview. The room opens in the browser instead,
 * where it runs as its own page, and this view is the place that checks the
 * server is there first and says plainly when it is not.
 */
class RoomViewProvider {
    constructor(context) {
        this.context = context;
        this.view = undefined;
        this.timer = undefined;
        this.driveBusy = false;
        this.driveResult = '';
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
                this.refresh(true);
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
            } else if (message.command === 'driveSignin') {
                this.driveSignin();
            } else if (message.command === 'driveBackup') {
                this.driveAction('backup');
            } else if (message.command === 'driveRestore') {
                this.driveAction('restore');
            } else if (message.command === 'driveRefresh') {
                this.refreshDrive();
            }
        });
        webviewView.webview.html = this.html(webviewView.webview);
        if (webviewView.visible) {
            this.refresh(true);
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

    async refresh(withDrive) {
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
        // Drive status is checked on first show and on demand, not on the
        // 30 second timer: every check exchanges a token and calls Drive,
        // so polling it would spend network and rate limit for nothing.
        if (withDrive) {
            this.refreshDrive();
        }
    }

    /**
     * Reads the Drive status and posts it to the panel.
     *
     * The panel shows the last result line with it, so a just-finished
     * backup or restore is not wiped by the refresh that follows it.
     */
    async refreshDrive() {
        if (!this.view) {
            return;
        }
        const status = await driveStatus(this.context);
        if (!this.view) {
            return;
        }
        this.view.webview.postMessage({
            command: 'driveStatus',
            signedIn: status.signedIn,
            email: status.email,
            reason: status.reason,
            lastBackup: status.lastBackup,
            scriptsMissing: status.scriptsMissing,
            busy: this.driveBusy,
            result: this.driveResult,
        });
    }

    /**
     * Runs the Google sign-in and reports the outcome.
     *
     * The sign-in opens the Google link in the browser, where Darren signs
     * in and grants Drive access. The script catches the reply on
     * loopback, saves the token at 0600, and exits. A non-zero exit means
     * the sign-in did not finish: the tail of the output says why, and the
     * panel shows it rather than claiming success.
     */
    async driveSignin() {
        if (this.driveBusy) {
            this.postDriveResult('A Drive action is already running.');
            return;
        }
        this.driveBusy = true;
        this.driveResult = 'Signing in with Google. Complete the sign-in in the browser.';
        this.refreshDrive();
        const result = await runDriveSignin(this.context, (url) => {
            vscode.env.openExternal(vscode.Uri.parse(url));
        });
        this.driveBusy = false;
        if (result.timedOut) {
            this.driveResult = 'Sign-in timed out. Press Sign in with Google to try again.';
        } else if (result.code !== 0) {
            this.driveResult = 'Sign-in failed: ' + lastLines(result);
        } else {
            this.driveResult = 'Signed in. Backups can now upload to Drive.';
        }
        this.refreshDrive();
    }

    /**
     * Runs one Drive action (backup or restore) behind the busy guard.
     *
     * Only one Drive action runs at a time: a second press while one is in
     * flight is ignored with a plain message, since two exports or two
     * restores racing each other would corrupt the snapshot. After the
     * action the Drive status refreshes, so the last backup line and the
     * sign-in line match what just happened.
     */
    async driveAction(kind) {
        if (this.driveBusy) {
            this.postDriveResult('A Drive action is already running.');
            return;
        }
        this.driveBusy = true;
        this.driveResult = kind === 'backup' ? 'Backing up to Drive.' : 'Restoring from Drive.';
        this.refreshDrive();
        const result = kind === 'backup'
            ? await driveBackup(this.context)
            : await driveRestore(this.context, (text) => {
                this.driveResult = text;
                this.refreshDrive();
            });
        this.driveBusy = false;
        this.driveResult = result.text;
        this.refreshDrive();
    }

    postDriveResult(text) {
        this.driveResult = text;
        if (this.view) {
            this.view.webview.postMessage({ command: 'driveResult', result: text, busy: this.driveBusy });
        }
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
<h2>StyxRoom</h2>
<p><span id="status">Checking the Hive Server&hellip;</span></p>
<p id="detail" class="muted"></p>
<p>
<button id="open" disabled>Open Room</button>
<button id="refresh" class="secondary">Recheck</button>
</p>
<p id="note" class="muted"></p>
<h2>Google Drive Sync</h2>
<p><span id="driveStatus">Checking Drive&hellip;</span></p>
<p id="driveBackup" class="muted"></p>
<p>
<button id="driveSignin">Sign in with Google</button>
<button id="driveBackupBtn">Backup now</button>
<button id="driveRestoreBtn">Restore</button>
<button id="driveRefreshBtn" class="secondary">Refresh</button>
</p>
<p id="driveResult" class="muted"></p>
<script nonce="${nonce}">
(function () {
    var vscode = acquireVsCodeApi();
    var statusEl = document.getElementById('status');
    var detailEl = document.getElementById('detail');
    var openEl = document.getElementById('open');
    var refreshEl = document.getElementById('refresh');
    var noteEl = document.getElementById('note');
    var driveStatusEl = document.getElementById('driveStatus');
    var driveBackupEl = document.getElementById('driveBackup');
    var driveSigninEl = document.getElementById('driveSignin');
    var driveBackupBtnEl = document.getElementById('driveBackupBtn');
    var driveRestoreBtnEl = document.getElementById('driveRestoreBtn');
    var driveRefreshBtnEl = document.getElementById('driveRefreshBtn');
    var driveResultEl = document.getElementById('driveResult');
    function setDriveBusy(busy) {
        driveSigninEl.disabled = busy;
        driveBackupBtnEl.disabled = busy;
        driveRestoreBtnEl.disabled = busy;
        driveRefreshBtnEl.disabled = busy;
    }
    openEl.addEventListener('click', function () {
        vscode.postMessage({ command: 'open' });
    });
    refreshEl.addEventListener('click', function () {
        statusEl.textContent = 'Checking the Hive Server\u2026';
        openEl.disabled = true;
        vscode.postMessage({ command: 'refresh' });
    });
    driveSigninEl.addEventListener('click', function () {
        driveResultEl.textContent = 'Signing in with Google. Complete the sign-in in the browser.';
        setDriveBusy(true);
        vscode.postMessage({ command: 'driveSignin' });
    });
    driveBackupBtnEl.addEventListener('click', function () {
        driveResultEl.textContent = 'Backing up to Drive.';
        setDriveBusy(true);
        vscode.postMessage({ command: 'driveBackup' });
    });
    driveRestoreBtnEl.addEventListener('click', function () {
        driveResultEl.textContent = 'Restoring from Drive.';
        setDriveBusy(true);
        vscode.postMessage({ command: 'driveRestore' });
    });
    driveRefreshBtnEl.addEventListener('click', function () {
        driveStatusEl.textContent = 'Checking Drive\u2026';
        vscode.postMessage({ command: 'driveRefresh' });
    });
    window.addEventListener('message', function (event) {
        var message = event.data;
        if (message.command === 'status') {
        if (message.running) {
            statusEl.textContent = 'Hive Server is running';
            detailEl.textContent = (message.version ? 'StyxRoom ' + message.version + ' at ' : 'Room at ') + message.url;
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
            noteEl.textContent = 'The server starts with the editor. If it stays down, the install has no StyxRoom bundle, or the server log at ~/.styxroom/launcher.log names the failure.';
            openEl.disabled = true;
        }
        } else if (message.command === 'driveStatus') {
            setDriveBusy(!!message.busy);
            if (message.scriptsMissing) {
                driveStatusEl.textContent = 'Drive sync is not available';
                driveBackupEl.textContent = message.reason || '';
            } else if (message.signedIn) {
                driveStatusEl.textContent = 'Signed in to Google Drive as ' + message.email;
                driveBackupEl.textContent = message.lastBackup
                    ? 'Last backup: ' + message.lastBackup.name + ' at ' + message.lastBackup.createdTime
                    : 'No backup in Drive yet.';
            } else {
                driveStatusEl.textContent = 'Not signed in to Google Drive';
                driveBackupEl.textContent = message.reason || 'Press Sign in with Google to connect Drive.';
            }
            if (typeof message.result === 'string') {
                driveResultEl.textContent = message.result;
            }
        } else if (message.command === 'driveResult') {
            setDriveBusy(!!message.busy);
            driveResultEl.textContent = message.result || '';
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
        vscode.commands.registerCommand(COMMAND_REFRESH, () => provider.refresh()),
        vscode.commands.registerCommand(COMMAND_DRIVE_SIGNIN, () => provider.driveSignin()),
        vscode.commands.registerCommand(COMMAND_DRIVE_BACKUP, () => provider.driveAction('backup')),
        vscode.commands.registerCommand(COMMAND_DRIVE_RESTORE, () => provider.driveAction('restore')),
        vscode.commands.registerCommand(COMMAND_DRIVE_REFRESH, () => provider.refreshDrive())
    );
    // Legacy command IDs, kept registered as aliases for one release so
    // existing keybindings and settings.json entries keep working. The
    // source copy used bare superhive.* and the bundled copy used
    // darrencode.superhive.*; both now use darrencode.superhive.*.
    for (const [legacy, current] of [
        ['superhive.open', COMMAND_OPEN],
        ['superhive.refresh', COMMAND_REFRESH],
        ['superhive.driveSignin', COMMAND_DRIVE_SIGNIN],
        ['superhive.driveBackup', COMMAND_DRIVE_BACKUP],
        ['superhive.driveRestore', COMMAND_DRIVE_RESTORE],
        ['superhive.driveRefresh', COMMAND_DRIVE_REFRESH],
        ['darrencode.superhive.open', COMMAND_OPEN],
        ['darrencode.superhive.refresh', COMMAND_REFRESH],
        ['darrencode.superhive.driveSignin', COMMAND_DRIVE_SIGNIN],
        ['darrencode.superhive.driveBackup', COMMAND_DRIVE_BACKUP],
        ['darrencode.superhive.driveRestore', COMMAND_DRIVE_RESTORE],
        ['darrencode.superhive.driveRefresh', COMMAND_DRIVE_REFRESH],
    ]) {
        context.subscriptions.push(
            vscode.commands.registerCommand(legacy, () => vscode.commands.executeCommand(current))
        );
    }
    context.subscriptions.push(
        vscode.commands.registerCommand(COMMAND_STOP, () => stopStyxRoomChild()),
        vscode.commands.registerCommand(COMMAND_START, () => startStyxRoomChild())
    );
}

function deactivate() {}

module.exports = { activate, deactivate };
