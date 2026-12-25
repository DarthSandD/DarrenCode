#!/usr/bin/env node
/**
 * DarrenCode Server Bootstrap
 * Launches VS Code Server (vscode-reh) with DarrenCode configuration.
 */

const path = require('path');
const fs = require('fs');
const os = require('os');
const crypto = require('crypto');

// Parse command-line arguments
const args = {};
process.argv.slice(2).forEach(arg => {
    const [key, value] = arg.split('=');
    args[key.replace(/^--/, '')] = value || true;
});

const HOST = args.host || '127.0.0.1';
const PORT = parseInt(args.port) || 13337;
const LOG_LEVEL = args.log || 'info';

const SERVER_DIR = path.dirname(__filename);
const REH_DIR = path.join(SERVER_DIR, 'vscode-reh');
const SOCKET_PATH = args['socket-path'];
if (SOCKET_PATH) {
    const owner = process.env.DARRENCODE_SERVER_RUN_ID || '';
    const name = crypto.createHash('sha256').update(owner).digest('hex').slice(0, 32);
    if (!process.env.TERMUX_APP__DATA_DIR) throw new Error('The private app data root is unavailable');
    const appRoot = fs.realpathSync(process.env.TERMUX_APP__DATA_DIR);
    const filesRoot = fs.realpathSync(path.dirname(SERVER_DIR));
    const relative = path.relative(appRoot, filesRoot);
    const expected = path.join(filesRoot, `e-${name}.sock`);
    if (!/^[A-Za-z0-9-]{1,128}$/.test(owner) || SOCKET_PATH !== expected ||
        !relative || relative === '..' || relative.startsWith(`..${path.sep}`) || path.isAbsolute(relative) ||
        Buffer.byteLength(SOCKET_PATH) >= 108) {
        throw new Error('The editor backend socket is not an app-private run path');
    }
}

// Folder migration for the darrencode -> darrencode rename (Finding 2, fix 1).
//
// productOverrides below now reports applicationName DarrenCode with data
// folders .darrencode / .darrencode-server / .darrencode-shared, so a fresh
// install writes there. An existing install already has .darrencode* folders
// with its settings, so this runs first, before the editor reads settings
// and before either bundled child is spawned: when the new folder does not
// exist and the old one does, move it. Rename first; if that fails, copy
// and verify the copy; if that fails too, leave the old folder in place and
// point the new path at it with a symlink, so the editor reads the existing
// data under the new name. The old folder is NEVER deleted: the new folder
// is only trusted once it is verified in place.
const DATA_FOLDER_MIGRATIONS = [
    ['.darrencode', '.darrencode'],
    ['.darrencode-server', '.darrencode-server'],
    ['.darrencode-shared', '.darrencode-shared'],
];
function migrateDataFolder(oldName, newName) {
    const home = os.homedir();
    const oldPath = path.join(home, oldName);
    const newPath = path.join(home, newName);
    let oldStat;
    try { oldStat = fs.statSync(oldPath); } catch (_) { return; }
    if (!oldStat.isDirectory()) return;
    try { if (fs.statSync(newPath).isDirectory()) return; } catch (_) { /* new folder missing: migrate */ }
    try {
        fs.renameSync(oldPath, newPath);
        if (fs.existsSync(newPath)) {
            console.log('[darrencode] migrated ' + oldName + ' to ' + newName + ' (rename).');
            return;
        }
    } catch (_) { /* fall through to copy */ }
    try {
        fs.cpSync(oldPath, newPath, { recursive: true });
        const oldCount = fs.readdirSync(oldPath).length;
        const newCount = fs.readdirSync(newPath).length;
        if (newCount === oldCount) {
            console.log('[darrencode] migrated ' + oldName + ' to ' + newName + ' (copy, ' + newCount + ' entries verified). Old folder kept in place.');
            return;
        }
        try { fs.rmSync(newPath, { recursive: true, force: true }); } catch (_) { /* alias step checks existence */ }
    } catch (_) { /* fall through to symlink alias */ }
    try {
        if (!fs.existsSync(newPath)) fs.symlinkSync(oldPath, newPath, 'dir');
        console.log('[darrencode] could not move ' + oldName + '; ' + newName + ' now points at the old folder so existing settings are kept.');
    } catch (_) {
        console.log('[darrencode] could not migrate ' + oldName + ' to ' + newName + '; existing data stays at ' + oldName + '.');
    }
}
function migrateDarrencodeDataFolders() {
    for (const pair of DATA_FOLDER_MIGRATIONS) migrateDataFolder(pair[0], pair[1]);
}
migrateDarrencodeDataFolders();

// Adaptive heap cap for the bundled children (Finding 3, fix 4).
// Desktop launcher uses 6144 MB; the phone used 512 MB for both children.
// 1024 MB on 12 GB devices (S23 Ultra, MemTotal ~11 GB), 512 MB on smaller
// ones (the 8 GB spares report MemTotal under 8 GiB). Read at spawn time
// from /proc/meminfo, so a device that reports nothing keeps the old cap.
function childHeapSizeMb() {
    try {
        const meminfo = fs.readFileSync('/proc/meminfo', 'utf8');
        const match = meminfo.match(/^MemTotal:\s+(\d+)\s+kB/m);
        if (match && Number(match[1]) / 1024 >= 8 * 1024) return 1024;
    } catch (_) { /* unknown device: small heap */ }
    return 512;
}

// Child watcher and stop/start control surface (Finding 1, fixes 1 and 5).
//
// server.js spawns two detached children (9Router on 20128, StyxRoom on
// 8787) and used to spawn each exactly once, with no exit handler: a child
// that died while the editor stayed up was never restarted. Each child is
// now registered here; on exit it is respawned with backoff (1s, doubling
// to a 30s cap) after re-probing its port, unless it was stopped on
// purpose. The same registry drives the stop/start surface the StyxRoom
// extension uses for a Drive restore.
//
// File-based control, under ~/.darrencode/child-control/ (same UID, same
// Linux layer, app-private; no new network port, nothing leaves loopback):
//   <key>.state.json  written by server.js on spawn/exit:
//                     {name, port, pid, running, paused, updatedAt}
//   <key>.paused      empty marker file; presence means SUPPRESSED: the
//                     watcher must not respawn this child. The extension
//                     creates it before stopping the child for a restore
//                     and deletes it when the restore is done.
//   <key>.start       empty request file; server.js polls every 2s, deletes
//                     it, and respawns the child through the same spawn
//                     function, but only when not paused and the port is
//                     free. Keys are "9router" and "styxroom".
// Stop flow (extension): create <key>.paused, SIGTERM the pid from the
// state file (SIGKILL if it is still answering after 5s), wait for the
// port to go quiet. Start flow: delete <key>.paused, create <key>.start,
// wait for /health to answer. A child stopped for restore is never
// respawned mid-restore because the paused marker is present throughout.
// Updated Styx installs win over the bundled copies. The Router panel's
// Update all installs styx-router / styxroom from npm into
// ~/.local/lib/node_modules; a restart must run that install, not the
// older bundle under usr/share, or updating would change nothing the
// user can see. The npm packages carry the same layout as the bundles
// (app/custom-server.js + BUILD_ID, dist/cli.js), so the spawn below
// only swaps the directory. A partial or unreadable install falls back
// to the bundle: the gateway coming up old beats not coming up.
function localStyxInstallDir(pkg, markerParts) {
    try {
        const dir = path.join(os.homedir(), '.local', 'lib', 'node_modules', pkg);
        const version = JSON.parse(fs.readFileSync(path.join(dir, 'package.json'), 'utf8')).version;
        if (typeof version !== 'string' || !/^\d+\.\d+\.\d+/.test(version)) return null;
        for (const parts of markerParts) {
            if (!fs.existsSync(path.join(dir, ...parts))) return null;
        }
        return dir;
    } catch (_) { return null; }
}
function nineRouterInstallDir() {
    return localStyxInstallDir('styx-router',
        [['app', 'custom-server.js'], ['app', '.next-cli-build', 'BUILD_ID']]) ||
        path.join(SERVER_DIR, '..', 'usr', 'share', '9router');
}
function superHiveInstallDir() {
    return localStyxInstallDir('styxroom', [['dist', 'cli.js']]) ||
        path.join(SERVER_DIR, '..', 'usr', 'share', 'superhive');
}
const CHILD_CONTROL_DIR = path.join(os.homedir(), '.darrencode', 'child-control');
const CHILD_WATCH_INTERVAL_MS = 2000;
const CHILD_RESTART_BASE_MS = 1000;
const CHILD_RESTART_MAX_MS = 30000;
const childRegistry = {
    nineRouter: { key: '9router', port: 20128, child: null, restarts: 0, restartTimer: null },
    superhive: { key: 'styxroom', port: 8787, child: null, restarts: 0, restartTimer: null },
};
function childControlPaths(key) {
    return {
        state: path.join(CHILD_CONTROL_DIR, key + '.state.json'),
        paused: path.join(CHILD_CONTROL_DIR, key + '.paused'),
        start: path.join(CHILD_CONTROL_DIR, key + '.start'),
    };
}
function childIsPaused(key) {
    try { return fs.existsSync(childControlPaths(key).paused); } catch (_) { return false; }
}
function writeChildState(entry) {
    try {
        fs.mkdirSync(CHILD_CONTROL_DIR, { recursive: true });
        fs.writeFileSync(childControlPaths(entry.key).state, JSON.stringify({
            name: entry.key,
            port: entry.port,
            pid: entry.child ? entry.child.pid : null,
            running: !!entry.child,
            paused: childIsPaused(entry.key),
            updatedAt: new Date().toISOString(),
        }) + '\n');
    } catch (_) { /* control state is best-effort */ }
}
function probeChildPort(port) {
    return new Promise((resolve) => {
        const socket = require('net').connect({ host: '127.0.0.1', port });
        socket.setTimeout(1500);
        socket.once('connect', () => { socket.destroy(); resolve(true); });
        socket.once('timeout', () => { socket.destroy(); resolve(false); });
        socket.once('error', () => resolve(false));
    });
}
function scheduleChildRestart(entry, spawnFn) {
    if (entry.restartTimer) return;
    const delay = Math.min(CHILD_RESTART_MAX_MS, CHILD_RESTART_BASE_MS * Math.pow(2, entry.restarts));
    entry.restartTimer = setTimeout(async () => {
        entry.restartTimer = null;
        if (childIsPaused(entry.key)) return;
        try { if (await probeChildPort(entry.port)) return; } catch (_) { /* spawn anyway */ }
        spawnFn();
    }, delay);
    if (entry.restartTimer.unref) entry.restartTimer.unref();
}
function registerChildSpawn(entry, child, spawnFn) {
    entry.child = child;
    entry.restarts = 0;
    writeChildState(entry);
    child.on('exit', () => {
        if (entry.child === child) entry.child = null;
        entry.restarts += 1;
        writeChildState(entry);
        if (childIsPaused(entry.key)) return;
        scheduleChildRestart(entry, spawnFn);
    });
    child.on('error', () => { /* 'exit' follows and handles the restart */ });
}
async function childControlTick(spawnFns) {
    for (const entry of Object.values(childRegistry)) {
        try {
            const paths = childControlPaths(entry.key);
            if (!fs.existsSync(paths.start)) continue;
            try { fs.unlinkSync(paths.start); } catch (_) { /* already consumed */ }
            if (childIsPaused(entry.key)) continue;
            if (entry.child) continue;
            if (await probeChildPort(entry.port)) continue;
            spawnFns[entry.key]();
        } catch (_) { /* one child's control tick never blocks the other */ }
    }
}
let childControlTimer = null;
function startChildControl(spawnFns) {
    if (childControlTimer) return;
    childControlTimer = setInterval(() => { childControlTick(spawnFns); }, CHILD_WATCH_INTERVAL_MS);
    if (childControlTimer.unref) childControlTimer.unref();
}

// BEGIN 9Router config guardrail (eileen/survival-guardrails, part 2 of 5)
//
// Where the 9Router config actually lives: NOT in the bundle. 9Router keeps
// all of its state in its data directory, DATA_DIR when set and ~/.9router
// otherwise: the SQLite database at db/data.sqlite (tables include combos,
// providerConnections, apiKeys, settings), the legacy db.json and
// api-keys.json from older releases, jwt-secret, and connect.env. On this
// device that directory is filesDir/home/.9router, app-private storage, so
// it survives an app update and a usr/ re-extraction but not an uninstall or
// a move to another phone. The bundle under usr/share/9router holds code
// only and must never contain state. The list below must stay identical to
// NINE_ROUTER_STATE_FILES in scripts/download-9router.sh, including .env:
// a file one list names and the other does not is a file the delete gate
// can allow wiping without a backup.
//
// The distinction this block enforces: modification is allowed, deletion
// is limited. Darren can edit and change the 9Router config at any time,
// by hand or through 9Router itself, and nothing here blocks that, makes
// any file read-only, or refuses a start because a config exists. What is
// limited is deleting or wiping a non-empty config.
//
// Rules this block enforces, every time the launcher is about to start
// 9Router and only then:
//   1. No step in this launcher deletes or fully overwrites a non-empty
//      config. This launcher writes nothing into the data directory except
//      appending to launcher.log, and 9Router's own writes, including
//      Darren editing values through it, pass through untouched.
//   2. Any step that would delete or fully overwrite a non-empty config
//      must call requireNineRouterBackupBeforeDelete first and must not
//      proceed unless it returns true, meaning a timestamped backup holding
//      byte-identical copies of every non-empty state file already exists,
//      or was just made by the guard itself.
//   3. Before the first start under a new bundle build, the existing state
//      is copied to a timestamped backup beside the data directory,
//      ~/.9router-backups/<BUILD_ID>-<timestamp>/, one backup per build.
//      A later start under the same build reuses that backup when it still
//      verifies, and makes a fresh copy when it does not.
//   4. The data directory 9Router itself uses is pinned with DATA_DIR when
//      the user has not set it, so a changed HOME cannot make 9Router boot
//      against a fresh empty database while the real config sits orphaned
//      elsewhere. A DATA_DIR the user set is always respected.
// A backup failure never stops the gateway from starting, because starting
// is not a delete step: the existing config is left untouched and the
// failure is logged. A backup failure does stop a delete or wipe step,
// through rule 2, until a verified backup exists.
const NINE_ROUTER_STATE_FILES = [
    path.join('db', 'data.sqlite'),
    path.join('db', 'data.sqlite-wal'),
    path.join('db', 'data.sqlite-shm'),
    'db.json',
    'api-keys.json',
    'config.json',
    'jwt-secret',
    'connect.env',
    '.env',
];

// The data directory 9Router will use: DATA_DIR when set, ~/.9router
// otherwise. A leading ~/ in DATA_DIR is expanded the way a shell would.
function nineRouterDataDir() {
    const override = process.env.DATA_DIR;
    if (override) {
        return override.startsWith('~/')
            ? path.join(os.homedir(), override.slice(2))
            : override;
    }
    return path.join(os.homedir(), '.9router');
}

// Answers whether backupDir holds a byte-identical copy of every
// non-empty state file currently in dataDir. False when the backup is
// missing, when any copy is missing, or when any copy differs. Used both
// to check a fresh backup just made and to re-check an older backup before
// reusing it, so a stale or tampered backup never counts as preserved.
function verifyNineRouterBackup(dataDir, backupDir) {
    if (!backupDir) return false;
    for (const rel of NINE_ROUTER_STATE_FILES) {
        let orig;
        try {
            const st = fs.statSync(path.join(dataDir, rel));
            if (!st.isFile() || st.size === 0) continue;
            orig = fs.readFileSync(path.join(dataDir, rel));
        } catch (_) { continue; }
        let copy;
        try {
            copy = fs.readFileSync(path.join(backupDir, rel));
        } catch (_) {
            return false;
        }
        if (!orig.equals(copy)) return false;
    }
    return true;
}

// The delete gate, rule 2 above. Call this before any step that would
// delete or fully overwrite a non-empty config, and proceed with that step
// only when it returns true. It returns true when there is no non-empty
// config to lose, or when a verified timestamped backup already exists.
// It returns false, and logs the refusal, when a non-empty config exists
// with no verified backup: the step must not run until the config is
// backed up. Editing a config value is not a delete step and never goes
// through this gate.
function requireNineRouterBackupBeforeDelete(dataDir, backupDir, appendLog) {
    const present = [];
    for (const rel of NINE_ROUTER_STATE_FILES) {
        try {
            const st = fs.statSync(path.join(dataDir, rel));
            if (st.isFile() && st.size > 0) present.push(rel);
        } catch (_) { /* absent, or unreadable: not existing config */ }
    }
    if (present.length === 0) {
        appendLog('9Router config guardrail: delete step allowed, no non-empty config in ' + dataDir + '.');
        return true;
    }
    if (!verifyNineRouterBackup(dataDir, backupDir)) {
        appendLog('9Router config guardrail: REFUSED delete/wipe of non-empty config in ' + dataDir + ' (' + present.join(', ') + '); no verified timestamped backup exists. Back it up first.');
        return false;
    }
    appendLog('9Router config guardrail: delete step allowed, verified backup at ' + backupDir + ' holds the config.');
    return true;
}

// Preserves and backs up an existing 9Router config, if there is one.
// nineRouterDir is the extracted bundle directory, used only to read the
// bundle BUILD_ID for the backup name. appendLog records each decision in
// the launcher log. Returns { dataDir, preserved, backupDir,
// backupVerified }, where backupVerified says the backup at backupDir was
// checked byte for byte against the live config. This function never
// blocks an edit: it only reads the config and copies it.
function guardNineRouterDataDir(nineRouterDir, appendLog) {
    const dataDir = nineRouterDataDir();
    const present = [];
    for (const rel of NINE_ROUTER_STATE_FILES) {
        try {
            const st = fs.statSync(path.join(dataDir, rel));
            if (st.isFile() && st.size > 0) present.push(rel);
        } catch (_) { /* absent, or unreadable: not existing config */ }
    }
    if (present.length === 0) {
        appendLog('9Router config guardrail: no existing config in ' + dataDir + '; first run will create a fresh one.');
        return { dataDir, preserved: false, backupDir: null, backupVerified: false };
    }
    appendLog('9Router config guardrail: preserved existing config in ' + dataDir + ' (' + present.join(', ') + '). Editing this config stays allowed; only deleting or wiping it is limited.');
    let buildId = 'unknown';
    try {
        buildId = fs.readFileSync(path.join(nineRouterDir, 'app', '.next-cli-build', 'BUILD_ID'), 'utf8').trim() || 'unknown';
    } catch (_) { /* the launcher already checked the file exists */ }
    const backupRoot = path.join(path.dirname(dataDir), '.9router-backups');
    try {
        for (const name of fs.readdirSync(backupRoot)) {
            if (name.startsWith(buildId + '-')) {
                const existing = path.join(backupRoot, name);
                if (verifyNineRouterBackup(dataDir, existing)) {
                    appendLog('9Router config guardrail: backup for build ' + buildId + ' already exists at ' + existing + ' and verifies; skipped.');
                    return { dataDir, preserved: true, backupDir: existing, backupVerified: true };
                }
                appendLog('9Router config guardrail: backup for build ' + buildId + ' at ' + existing + ' does not verify against the live config; making a fresh copy.');
            }
        }
    } catch (_) { /* no backups yet */ }
    const stamp = new Date().toISOString().replace(/[:.]/g, '-');
    const backupDir = path.join(backupRoot, buildId + '-' + stamp);
    try {
        for (const rel of present) {
            const dest = path.join(backupDir, rel);
            fs.mkdirSync(path.dirname(dest), { recursive: true });
            fs.copyFileSync(path.join(dataDir, rel), dest);
        }
        appendLog('9Router config guardrail: backed up existing config to ' + backupDir + '.');
        const verified = verifyNineRouterBackup(dataDir, backupDir);
        if (!verified) appendLog('9Router config guardrail: fresh backup at ' + backupDir + ' does not verify; treat the config as unbacked-up.');
        return { dataDir, preserved: true, backupDir, backupVerified: verified };
    } catch (e) {
        appendLog('9Router config guardrail: backup failed (' + e.message + '); existing config left untouched.');
        return { dataDir, preserved: true, backupDir: null, backupVerified: false };
    }
}
// END 9Router config guardrail

// Start the bundled 9Router gateway if it is present and nothing is already
// serving on its port. DarrenCode seeds Claude Code with ANTHROPIC_BASE_URL
// pointing at 127.0.0.1:20128, so a fresh install has a provider without the
// user starting anything. Launch app/custom-server.js directly instead of
// cli.js: Node 24's built-in node:sqlite works offline, whereas cli.js tries
// to run `npm install` for sql.js, better-sqlite3 and systray2 on first boot.
// Non-fatal by construction: a build without the bundle, a busy port or a
// failed spawn leaves the editor exactly as it was.
function spawnNineRouterChild() {
    try {
        const nineRouterDir = nineRouterInstallDir();
        const customServer = path.join(nineRouterDir, 'app', 'custom-server.js');
        // The launcher log lives beside the config it describes:
        // in the data directory 9Router actually uses, not always
        // in ~/.9router, so a DATA_DIR override does not split the
        // log from the config or create a stray ~/.9router.
        const logDir = nineRouterDataDir();
        fs.mkdirSync(logDir, { recursive: true });
        const logPath = path.join(logDir, 'launcher.log');
        const appendGuardLog = (line) => {
            try { fs.appendFileSync(logPath, new Date().toISOString() + ' ' + line + '\n'); } catch (_) { /* optional gateway */ }
        };
        // 9Router config guardrail (see the block above): preserve
        // any existing config and back it up once per bundle build
        // before 9Router itself can write to it. Editing the config
        // stays allowed. This launcher performs no delete or wipe
        // step on the config, and starting 9Router is not one, so
        // the start below proceeds even if the backup just failed.
        // Any step added later that would delete or fully overwrite
        // the config must call requireNineRouterBackupBeforeDelete
        // with guard.dataDir and guard.backupDir first, and must
        // not run unless it returns true.
        const guard = guardNineRouterDataDir(nineRouterDir, appendGuardLog);
        const log = fs.openSync(logPath, 'a');
        const env = Object.assign({}, process.env, {
            PORT: '20128',
            HOSTNAME: '127.0.0.1',
            NODE_PATH: [
                path.join(nineRouterDir, 'app', 'node_modules'),
                process.env.NODE_PATH || '',
            ].filter(Boolean).join(path.delimiter),
        });
        // Pin the data directory 9Router boots against, unless the
        // user set DATA_DIR. See the guardrail block above.
        if (!process.env.DATA_DIR) env.DATA_DIR = guard.dataDir;
        delete env.NODE_OPTIONS;
        const child = require('child_process').spawn(
            process.execPath,
            ['--max-old-space-size=' + childHeapSizeMb(), customServer],
            { cwd: path.dirname(customServer), detached: true, stdio: ['ignore', log, log], env }
        );
        child.unref();
        registerChildSpawn(childRegistry.nineRouter, child, spawnNineRouterChild);
    } catch (_) { /* optional gateway */ }
}

(function startBundledNineRouter() {
    try {
        const nineRouterDir = nineRouterInstallDir();
        const customServer = path.join(nineRouterDir, 'app', 'custom-server.js');
        const buildId = path.join(nineRouterDir, 'app', '.next-cli-build', 'BUILD_ID');
        if (!fs.existsSync(customServer) || !fs.existsSync(buildId)) return;
        if (childIsPaused('9router')) return;
        const net = require('net');
        const probe = net.connect({ host: '127.0.0.1', port: 20128 });
        probe.setTimeout(1500);
        probe.once('connect', () => probe.destroy());
        probe.once('timeout', () => probe.destroy());
        probe.once('error', () => {
            if (childIsPaused('9router')) return;
            spawnNineRouterChild();
        });
    } catch (_) { /* optional gateway */ }
})();
// Start the bundled StyxRoom server, if present, so the app can host a Hive
// room that the agent CLIs already installed here join. Same shape and same
// reasoning as the 9Router launcher above: optional, non-fatal, and skipped
// when the port is already answering.
//
// It runs on this Node, not a second runtime, and the vendored bundle carries a
// better-sqlite3 stand-in over node:sqlite, so no native module is involved.
// State goes to ~/.styxroom beside the CLI's own, so an agent started from the
// terminal and one started from the web UI share a database.
//
// Bound to loopback: this is the phone hosting its own room. Reaching it from
// another device is a deliberate act (--host), not something an install does by
// accident.
function spawnSuperHiveChild() {
    try {
        const hiveDir = superHiveInstallDir();
        const cli = path.join(hiveDir, 'dist', 'cli.js');
        const port = Number(process.env.SUPERHIVE_PORT) || 8787;
        const logDir = path.join(os.homedir(), '.styxroom');
        fs.mkdirSync(logDir, { recursive: true });
        const log = fs.openSync(path.join(logDir, 'launcher.log'), 'a');
        const env = Object.assign({}, process.env, {
            SUPERHIVE_PORT: String(port),
        });
        delete env.NODE_OPTIONS;
        const child = require('child_process').spawn(
            process.execPath,
            ['--max-old-space-size=' + childHeapSizeMb(), cli, 'start',
             '--port', String(port),
             '--host', '127.0.0.1',
             '--no-open'],
            { cwd: hiveDir, detached: true, stdio: ['ignore', log, log], env }
        );
        child.unref();
        registerChildSpawn(childRegistry.superhive, child, spawnSuperHiveChild);
        // Optional StyxRoom state backup, env-gated and non-fatal.
        // It runs here, only when this start actually launched the
        // server, not on every server.js load: the old spot ran
        // before the server started, and also when the port was
        // already answering or the bundle was absent. Upload to
        // Drive still needs Darren's credential and a manual run
        // of drive_sync.py; see scripts/superhive-drive-sync/README.md.
        // At most one export a day: the editor starts often, and an
        // export on every start would fill ~/.styxroom-backups
        // without bound. A backup made in the last 24 hours skips
        // this one.
        if (process.env.SUPERHIVE_BACKUP_ON_START === '1') {
            try {
                const backupScript = path.join(SERVER_DIR, 'superhive-backup', 'superhive_backup.py');
                const backupDir = path.join(os.homedir(), '.styxroom-backups');
                if (fs.existsSync(backupScript)) {
                    fs.mkdirSync(backupDir, { recursive: true });
                    const recent = fs.readdirSync(backupDir).some((name) => {
                        if (!name.startsWith('styxroom-backup-') || !name.endsWith('.tar.gz')) return false;
                        try {
                            return Date.now() - fs.statSync(path.join(backupDir, name)).mtimeMs < 24 * 60 * 60 * 1000;
                        } catch (_) { return false; }
                    });
                    if (!recent) {
                        const backup = require('child_process').spawn(
                            'python3', [backupScript, 'export'],
                            { cwd: backupDir, stdio: 'ignore', detached: true });
                        backup.on('error', () => {});
                        backup.unref();
                    }
                }
            } catch (_) { /* backup is optional */ }
        }
    } catch (_) { /* optional room server */ }
}

(function startBundledSuperHive() {
    try {
        const hiveDir = superHiveInstallDir();
        const cli = path.join(hiveDir, 'dist', 'cli.js');
        if (!fs.existsSync(cli)) return;
        if (childIsPaused('styxroom')) return;
        const net = require('net');
        const port = Number(process.env.SUPERHIVE_PORT) || 8787;
        const probe = net.connect({ host: '127.0.0.1', port });
        probe.setTimeout(1500);
        probe.once('connect', () => probe.destroy());
        probe.once('timeout', () => probe.destroy());
        probe.once('error', () => {
            if (childIsPaused('styxroom')) return;
            spawnSuperHiveChild();
        });
    } catch (_) { /* optional room server */ }
})();

// Poll the child-control directory for start requests from the StyxRoom
// extension (see the control-surface block above): a <key>.start file
// respawns that child through the same spawn function, unless paused.
startChildControl({ '9router': spawnNineRouterChild, 'styxroom': spawnSuperHiveChild });
// The tail of the intent address the same page navigates to, with or without the
// package a previous start pinned into it, for the same idempotence.
const CALLBACK_INTENT = /#Intent;scheme=darrencode;(?:package=[A-Za-z0-9._]+;)?end/;

// Which external addresses open without the "Do you want DarrenCode to open the
// external website?" confirmation.
//
// github.com is not a convenience. The GitHub sign-in this build tries first is the
// device-code flow, and it ends in env.openExternal("https://github.com/login/device"),
// so without this entry the one screen between a user and a signed-in editor is a
// confirmation dialog. login.microsoftonline.com is the same case for the Microsoft
// sign-in, whose authorisation page is opened the same way. Everything else the
// workbench opens keeps the prompt.
//
// Loopback is deliberately absent. The matcher answers for localhost, *.localhost,
// 127.0.0.1 and [::1] on any port before it ever consults this list, so a dev-server
// preview already opens without a prompt and an entry here would only look like it
// was doing the work.
//
// Written with the scheme, so a bare host cannot also match plain http.
const TRUSTED_LINK_DOMAINS = ['https://open-vsx.org', 'https://github.com', 'https://login.microsoftonline.com'];

// What says the workbench page has already been given the list above, so a second
// start does not stack a second copy of the same script into it.
const TRUSTED_DOMAINS_MARKER = 'darrencode-trusted-domains';

// The extensions the editor offers to install, and the reason this list exists at
// all rather than leaving people to search.
//
// Open VSX does not return ms-python.black-formatter for any text search, its own
// /api/-/search included, so the Extensions view cannot surface it however the
// query is phrased. Looking it up by identifier does return it, which is the route
// a recommendation takes, so a recommendation reaches an extension a search cannot.
// The one a search does return, mikoz.black-py, formats only once black has been
// installed separately with pip and stays silent when it has not.
//
// `languages` rather than a `**/*.py` glob: it also catches a file the editor knows
// is Python without the suffix saying so, and the workbench re-evaluates it when the
// language of an open file changes. `whenNotInstalled` names the extension itself so
// the offer stops once it is accepted, stated here rather than left to the
// notification service's own filtering, which is not measured.
const EXTENSION_RECOMMENDATIONS = {
    'ms-python.black-formatter': {
        onFileOpen: [
            {
                languages: ['python'],
                important: true,
                whenNotInstalled: ['ms-python.black-formatter'],
            },
        ],
    },
};

// What says the page already carries the recommendations. Separate from the marker
// above so either script can be added to a page that already has the other.
const RECOMMENDATIONS_MARKER = 'darrencode-extension-recommendations';

// What says the page already fetches web extension files from Open VSX itself;
// see the block that adds it.
const EXTENSION_RESOURCES_MARKER = 'darrencode-extension-resources';

// What says the page already starts on the last theme; see the block that adds it.
const INITIAL_THEME_MARKER = 'darrencode-initial-theme';

// What says the page already carries the first-layout defaults; see the block that
// adds them.
const CONFIGURATION_DEFAULTS_MARKER = 'darrencode-configuration-defaults';

// The object the app gives the page to post the colour it paints itself with,
// PAGE_COLOR_OBJECT in DarrenCodeWebView.kt; see the block that adds the script.
const PAGE_COLOR_OBJECT = 'darrencodePageColor';

// The theme type for each base theme, as the workbench names it in its splash
// and in a class of its own element.
const SPLASH_THEME_TYPES = { 'vs': 'light', 'vs-dark': 'dark', 'hc-black': 'hcDark', 'hc-light': 'hcLight' };

// The splash colours the starting theme is given and a folder's record keeps,
// keyed to the colour id each is.
// The parts that fill the screen, and no more: everything else takes the registry
// default for the theme type until the real theme arrives a few seconds later.
const SPLASH_COLOR_IDS = {
    foreground: 'foreground',
    editorBackground: 'editor.background',
    titleBarBackground: 'titleBar.activeBackground',
    activityBarBackground: 'activityBar.background',
    sideBarBackground: 'sideBar.background',
    panelBackground: 'panel.background',
    statusBarBackground: 'statusBar.background',
    statusBarNoFolderBackground: 'statusBar.noFolderBackground',
};

// The older names a setting may still give a theme of the server's own, and the
// id each now has: the names upstream's migrateThemeSettingsId maps, which the
// theme service finds a theme by but its first comparison does not.
const RENAMED_THEMES = {
    'Default Dark Modern': 'Dark Modern',
    'Default Light Modern': 'Light Modern',
    'Default Dark+': 'Dark+',
    'Default Light+': 'Light+',
    'Experimental Dark': 'Dark 2026',
    'VS Code Dark': 'Dark 2026',
    'Experimental Light': 'Light 2026',
    'VS Code Light': 'Light 2026',
};

/**
 * The look of each colour theme the server tree's own extensions contribute, by
 * the id a `workbench.colorTheme` setting names it with: its base theme and the
 * splash colours its file and the files it includes set, in the shape of a
 * folder's record in the page script below. A colour a theme leaves to the
 * registry is left out, as the workbench would leave it.
 *
 * Read from the tree once, when the script is written into the page: these
 * themes change only with the tree. A theme an installed extension contributes
 * is not here, and a folder naming one starts on what its own record holds.
 */
function builtInThemeLooks(extensionsDir) {
    const looks = {};
    const colorsOf = (file, depth) => {
        const theme = JSON.parse(fs.readFileSync(file, 'utf8'));
        const included = theme.include && depth < 4 ? colorsOf(path.join(path.dirname(file), theme.include), depth + 1) : {};
        return Object.assign(included, theme.colors);
    };
    let dirs;
    try {
        dirs = fs.readdirSync(extensionsDir);
    } catch (e) {
        return looks;
    }
    for (const dir of dirs) {
        let themes;
        try {
            themes = JSON.parse(fs.readFileSync(path.join(extensionsDir, dir, 'package.json'), 'utf8')).contributes.themes;
        } catch (e) {
            continue;
        }
        for (const theme of Array.isArray(themes) ? themes : []) {
            // The id the workbench gives a theme, its label when it has none; a
            // label still to be localized cannot be what a setting holds.
            const id = theme.id || theme.label;
            if (typeof id !== 'string' || id.startsWith('%')) continue;
            try {
                const colors = colorsOf(path.join(extensionsDir, dir, theme.path), 0);
                // In lower case, as the workbench writes a colour: the page posts
                // its colour only when it changes, and once the workbench shows
                // this theme its colour is then the same string.
                const color = (colorId) => (typeof colors[colorId] === 'string' ? colors[colorId].toLowerCase() : undefined);
                const colorInfo = { background: color('editor.background') };
                for (const [key, colorId] of Object.entries(SPLASH_COLOR_IDS)) colorInfo[key] = color(colorId);
                looks[id] = { baseTheme: theme.uiTheme || 'vs-dark', colorInfo };
            } catch (e) {
                // A theme whose file does not read is left to its record.
            }
        }
    }
    return looks;
}

/**
 * Replaces a file in one step, the way the product.json rewrite below does.
 *
 * This process is killed as a matter of routine, by the OOM killer and by
 * Android's phantom-process limit, so an in-place write interrupted partway
 * leaves a truncated file. rename(2) lands either side of a kill and never
 * inside it, and a write that cannot finish leaves the existing file untouched.
 */
function writeThroughRename(target, contents, mode) {
    const tmp = `${target}.${process.pid}.tmp`;
    try {
        fs.writeFileSync(tmp, contents, mode === undefined ? undefined : { mode });
        fs.renameSync(tmp, target);
    } catch (e) {
        try { fs.unlinkSync(tmp); } catch { /* nothing was written */ }
        throw e;
    }
}

/**
 * Adds one script to the workbench page, once. Answers whether it added it.
 *
 * Everything the page needs that `product.json` cannot carry arrives this way, so
 * the shape is shared rather than written out per caller. The caller supplies the
 * lines that read and mutate `settings`, or a function answering them for lines
 * that cost something to build, which runs only when the script is added; the
 * wrapper around them, the marker that makes a second start a no-op, and the
 * write are the same every time.
 *
 * The tag is written the way the page's own inline scripts are, because the policy
 * the server sends with the page trusts only that shape. From 1.138 each of them
 * carries `nonce="{{WORKBENCH_SCRIPT_NONCE}}"`, which the server fills with a fresh
 * nonce per request and names in `script-src`, and a script without it is refused.
 * Before that the server hashed every BARE `<script>` out of the page it had built,
 * so a tag carrying any attribute was the one refused.
 *
 * A page that is not there is not a page this can fix, and a missing server tree is
 * already a failed start and a build-time gate in verify-server-tree.py. A page that
 * is there but carries no configuration element is a tree this does not understand,
 * and that is worth reporting rather than passing over.
 */
function extendWorkbenchPage(pagePath, marker, lines) {
    const html = fs.existsSync(pagePath) ? fs.readFileSync(pagePath, 'utf8') : null;
    if (html === null || html.includes(marker)) {
        return false;
    }
    const anchor =
        '<meta id="vscode-workbench-web-configuration" data-settings="{{WORKBENCH_WEB_CONFIGURATION}}">';
    if (!html.includes(anchor)) {
        throw new Error('the workbench page does not carry the configuration element this extends');
    }
    const nonce = '{{WORKBENCH_SCRIPT_NONCE}}';
    const open = html.includes(`<script nonce="${nonce}">`) ? `<script nonce="${nonce}">` : '<script>';
    const script = [
        '',
        `\t\t${open}`,
        `\t\t\t/* ${marker} */`,
        '\t\t\t(function () {',
        "\t\t\t\tvar el = document.getElementById('vscode-workbench-web-configuration');",
        '\t\t\t\tif (!el) { return; }',
        '\t\t\t\ttry {',
        "\t\t\t\t\tvar settings = JSON.parse(el.getAttribute('data-settings'));",
        ...(typeof lines === 'function' ? lines() : lines),
        "\t\t\t\t\tel.setAttribute('data-settings', JSON.stringify(settings));",
        '\t\t\t\t} catch (e) { /* a broken configuration is the workbench own report to make */ }',
        '\t\t\t})();',
        '\t\t</script>',
    ].join('\n');
    writeThroughRename(pagePath, html.replace(anchor, () => anchor + script));
    return true;
}

// How long the editor server gets to answer a SIGTERM before it is SIGKILLed.
// Bounded from outside: ProcessManager force-kills this process a second after
// sending the signal, so anything at or beyond that never runs at all.
const CHILD_KILL_AFTER_SIGTERM_MS = 700;

// Product configuration override. Applied with a shallow Object.assign, so each
// nested object here replaces the built one whole. One key below, nlsCoreBaseUrl,
// is built from the port, and why it has to be is written beside it; nothing else
// here depends on it, and the comment used to say that of the whole object.
const productOverrides = {
    nameShort: 'DarrenCode',
    nameLong: 'DarrenCode',
    applicationName: 'DarrenCode',
    dataFolderName: '.darrencode',
    serverApplicationName: 'darrencode-server',
    serverDataFolderName: '.darrencode-server',
    sharedDataFolderName: '.darrencode-shared',
    urlProtocol: 'darrencode',
    quality: 'stable',
    extensionsGallery: {
        serviceUrl: 'https://open-vsx.org/vscode/gallery',
        itemUrl: 'https://open-vsx.org/vscode/item',
        resourceUrlTemplate: 'https://open-vsx.org/vscode/unpkg/{publisher}/{name}/{version}/{path}',
        controlUrl: '',
        nlsBaseUrl: ''
    },
    linkProtectionTrustedDomains: TRUSTED_LINK_DOMAINS,
    telemetryOptIn: false,
    enableTelemetry: false,
    // Where the page is told to fetch its translated interface strings.
    //
    // `out/server-main.js` appends `<commit>/<version>/<locale>/nls.messages.js`
    // to this and puts the result in a script tag, and hands the page an empty
    // src when the key is missing, which is why the interface used to be English
    // whatever language the device was in. The address is a path on the app's own
    // origin, and nothing serves it over HTTP: the Android WebView answers it
    // from the bundles in the APK. See DarrenCodeWebViewClient.NLS_PATH_PREFIX,
    // which is the other half of this contract.
    //
    // Only ever requested when the locale does not start with "en", so an
    // English device never asks for it at all.
    //
    // A whole address rather than the bare path, because the same value is put
    // into the page's `script-src` Content-Security-Policy by the same function
    // that builds the script tag. A path is not a valid CSP source: the browser
    // drops that entry, says so in the console on every load, and the bundle
    // then loads only because 'self' happens to be in the list beside it. It is
    // this app's own origin either way, so naming it in full costs nothing and
    // stops the interface from silently falling back to English the day that
    // list gets stricter.
    nlsCoreBaseUrl: `http://${HOST}:${PORT}/_nls/`
    // CDN URLs (webEndpointUrl, webviewContentExternalBaseUrlTemplate) are hardcoded
    // in workbench.js and cannot be overridden via product.json. The Android WebView
    // intercepts *.vscode-cdn.net requests and redirects them to localhost instead.
};

function log(level, message) {
    const levels = { error: 0, warn: 1, info: 2, debug: 3 };
    if (levels[level] <= levels[LOG_LEVEL]) {
        const timestamp = new Date().toISOString();
        console.log(`[${timestamp}] [${level}] ${message}`);
    }
}

// Check if vscode-reh exists
//
// A missing entry point ends this process rather than binding the port with
// something else. What used to stand in was a minimal HTTP server answering 200
// to every path -- `/version` included, which is exactly what ProcessManager's
// readiness probe accepts -- serving a page that told whoever was holding the
// phone to run two shell scripts from this repository. So a broken install
// reported a healthy start and put developer instructions in front of a user,
// which is a worse outcome than the failure it was standing in for. Exiting
// non-zero leaves the port unbound, the readiness poll fails, and the log names
// the file that is missing.
const rehEntryPoint = path.join(REH_DIR, 'out', 'server-main.js');
if (!fs.existsSync(rehEntryPoint)) {
    log('error', `vscode-reh entry point not found at ${rehEntryPoint}`);
    log('error', 'The server tree was never unpacked, or was removed after setup ' +
        'recorded it. Clearing app data re-runs the extraction; in a checkout, ' +
        './scripts/fetch-vscode-oss.sh && ./scripts/package-assets.sh builds it.');
    process.exit(1);
} else {
    // Launch VS Code Server
    log('info', `Starting VS Code Server on http://${HOST}:${PORT}`);

    // Inject product overrides

    // English, and not because the device might not be: this variable cannot
    // decide the language whatever is written into it. `out/server-main.js`
    // resolves its own configuration with `userLocale` and `osLocale` hardcoded
    // to "en" and then assigns the result over this variable, before anything
    // reads it, so the value here reaches nothing. The node extension host is
    // not a way round it for the host's own messages: the server builds that
    // child's environment through `resolveNLSConfiguration`, which answers
    // `resolvedLanguage: "en"` without a `languagepacks.json`. What an extension
    // reads through `vscode.env.language` and `vscode.l10n` is another path: the
    // shipped `extensionHostProcess.js` takes it from `appLanguage`, which the web
    // client sends (read there, not measured on a device).
    //
    // An extension MANIFEST takes a different path and needs no language pack:
    // `RemoteExtensionsScannerService.scanExtensions` is keyed on the language
    // the client sends, and reads `package.nls.<language>.json` beside each
    // `package.json`. That is how the bundled extensions' commands, settings and
    // walkthrough are translated, and why the bundle names this app resolves are
    // also filenames those manifests have to match.
    //
    // What the device's language does reach is the page, which gets its strings
    // over HTTP (see nlsCoreBaseUrl above), so the interface is translated and
    // the strings this process logs are not. Removing this line is not the
    // cleanup it looks like: it predates the translations and the shape it
    // writes is what the loader expects if upstream ever stops overwriting it.
    process.env.VSCODE_NLS_CONFIG = JSON.stringify({ locale: 'en', availableLanguages: {} });

    // Override product.json.
    //
    // Through a temporary file and a rename, because this process is killed as a
    // matter of routine -- ProcessManager's watchdog exists to notice SIGKILL
    // from the OOM killer and from Android's phantom-process limit. An in-place
    // writeFileSync interrupted partway leaves truncated JSON, and rename(2)
    // replaces the file in one step instead: a kill lands either side of it and
    // never inside it. It also means a write that cannot finish -- no space, a
    // directory that turned read-only -- leaves the existing file untouched
    // rather than half-replaced.
    //
    // No fsync. The threat here is the process dying, not the device losing
    // power, and the page cache outlives the process.
    const productJsonPath = path.join(REH_DIR, 'product.json');
    if (fs.existsSync(productJsonPath)) {
        try {
            const product = JSON.parse(fs.readFileSync(productJsonPath, 'utf8'));
            Object.assign(product, productOverrides);
            const tmpPath = `${productJsonPath}.${process.pid}.tmp`;
            try {
                fs.writeFileSync(tmpPath, JSON.stringify(product, null, 2));
                fs.renameSync(tmpPath, productJsonPath);
            } catch (e) {
                try { fs.unlinkSync(tmpPath); } catch { /* nothing was written */ }
                throw e;
            }
            log('info', 'Product configuration updated');
        } catch (e) {
            // Carrying on beats exiting. The watchdog restarts this process, so
            // an uncaught throw here is a crash loop that ends on the page saying
            // the server could not be restarted, with no editor at all; the
            // server below will report the same file in its own terms, after this
            // line has already named it.
            log('error', `Could not apply the product configuration to ${productJsonPath}: ${e.message}`);
            log('error', 'A truncated product.json is repaired by the asset extraction that ' +
                'runs on the next app update, or by clearing app data.');
        }
    }

    // Pin the sign-in callback intent to this app's package.
    //
    // The `darrencode://callback` scheme is one any installed app can declare, and
    // `callback.html` runs in the browser, so an unpinned intent resolves to every
    // app declaring it and the browser shows a chooser: picking the wrong entry
    // hands that app the provider's result. A debug and a release build installed
    // side by side declare it twice with nothing malicious involved.
    //
    // DARRENCODE_PACKAGE comes from Environment.kt, so a debug build pins its own
    // `.debug` id. A missing or malformed value leaves the intent unpinned, which
    // is how it always was.
    //
    // What proves a callback is the browser's and not some other app's is no
    // longer written here. It used to be a per-run secret bound into this same
    // page, and `/callback` is answered before the connection-token check (patch
    // 0012), so a plain GET over loopback from another uid returned the page with
    // that secret in it, measured on an API 33 emulator. The secret is minted per
    // request by the workbench instead (patch 0019), travels out in the callback
    // URL the extension redirects to and comes back in its query; nothing serves
    // it.
    //
    // Rewritten on every start, like product.json above and through the same
    // temporary file and rename, and idempotent: the pattern matches the page
    // whether it is pristine or already pinned.
    const callbackHtmlPath = path.join(REH_DIR, 'out/vs/code/browser/workbench/callback.html');
    // An upgrade from a build that bound a secret into the page leaves that
    // secret on disk, where nothing reads it any more. Removed here rather than
    // left: it is the value those builds accepted a callback on, and an install
    // that keeps it keeps a live secret for a mechanism that is gone.
    try { fs.unlinkSync(path.join(SERVER_DIR, 'auth-callback.nonce')); } catch { /* already gone */ }
    try {
        const html = fs.readFileSync(callbackHtmlPath, 'utf8');
        const pkg = process.env.DARRENCODE_PACKAGE || '';
        if (!/^[A-Za-z]\w*(\.[A-Za-z]\w*)+$/.test(pkg)) {
            throw new Error('DARRENCODE_PACKAGE is missing or malformed');
        }
        if (!CALLBACK_INTENT.test(html)) {
            throw new Error('the callback page does not build the intent this pins');
        }
        writeThroughRename(
            callbackHtmlPath,
            html.replace(CALLBACK_INTENT, `#Intent;scheme=darrencode;package=${pkg};end`)
        );
        log('info', 'Sign-in callback intent pinned to ' + pkg);
    } catch (e) {
        log('error', `Could not pin the sign-in callback intent: ${e.message}`);
        log('error', 'Sign-in still works; the intent may offer a chooser.');
    }

    // Give the page the trusted-domain list, which the product.json rewrite above
    // cannot reach.
    //
    // That rewrite reaches THIS process's IProductService and stops there. The page
    // never reads the file: the product object is inlined into the workbench bundle
    // at build time, and the only product the server hands the page at runtime is a
    // three-key object that does not carry this list. So what the confirmation
    // dialog consults is branding/product.json as it stood at the last server build,
    // and widening it there alone would reach a device only after a server
    // rebuild and a new server release.
    //
    // The workbench adds `additionalTrustedDomains` from its web construction
    // options to whatever the product lists, and those options are JSON in a meta
    // element of a page this server rebuilds FROM A TEMPLATE ON EVERY REQUEST. So a
    // script added to that template arrives with an ordinary app update, where
    // editing the bundle would not: /static is served `max-age=31536000` with no
    // ETag and no Last-Modified under a URL that does not change between runs, so a
    // WebView that has loaded this build once would keep its cached bundle for a
    // year and never see the edit. The document carries no caching headers at all.
    //
    // branding/product.json carries open-vsx.org and github.com for the next server
    // build, but not login.microsoftonline.com: a branding list the published tree
    // does not carry fails fetch-vscode-oss.sh, so that entry joins it with the next
    // server rebuild. Whatever the branding holds, this still adds every entry: the
    // membership test below sees only `additionalTrustedDomains`, which the server
    // never sets, and the workbench appends that list to the inlined one without
    // removing repeats. A repeated entry matches the same addresses, so it is
    // harmless, and the script can go only once the oldest server release shipped
    // carries every entry of TRUSTED_LINK_DOMAINS in its branding.
    // How the script is inserted, and which tag it has to use, is at
    // [extendWorkbenchPage].
    const workbenchHtmlPath = path.join(REH_DIR, 'out/vs/code/browser/workbench/workbench.html');
    try {
        const added = extendWorkbenchPage(workbenchHtmlPath, TRUSTED_DOMAINS_MARKER, [
            '\t\t\t\t\tvar trusted = settings.additionalTrustedDomains || [];',
            `\t\t\t\t\tvar wanted = ${JSON.stringify(TRUSTED_LINK_DOMAINS)};`,
            '\t\t\t\t\tfor (var i = 0; i < wanted.length; i++) {',
            '\t\t\t\t\t\tif (trusted.indexOf(wanted[i]) === -1) { trusted.push(wanted[i]); }',
            '\t\t\t\t\t}',
            '\t\t\t\t\tsettings.additionalTrustedDomains = trusted;',
        ]);
        if (added) {
            log('info', 'Trusted link domains given to the workbench page');
        }
    } catch (e) {
        log('error', `Could not widen the trusted link domains: ${e.message}`);
        log('error', 'External links still open, behind the confirmation dialog.');
    }

    // Let the page fetch web extension files from Open VSX itself. The server
    // rewrites the gallery template to a local URL, and its resource handler
    // reads the leading slash in that path as an empty host and returns 403,
    // so a web extension install fails on its file list and manifest. Open VSX
    // answers cross-origin requests, so the page can use the configured HTTPS
    // template directly; the server still downloads the VSIX for the installs
    // it performs itself.
    try {
        const added = extendWorkbenchPage(workbenchHtmlPath, EXTENSION_RESOURCES_MARKER, [
            '\t\t\t\t\tvar gallery = settings.productConfiguration && settings.productConfiguration.extensionsGallery;',
            '\t\t\t\t\tif (gallery) {',
            `\t\t\t\t\t\tgallery.resourceUrlTemplate = ${JSON.stringify(productOverrides.extensionsGallery.resourceUrlTemplate)};`,
            '\t\t\t\t\t}',
        ]);
        if (added) {
            log('info', 'Open VSX resource URL given to the workbench page');
        }
    } catch (e) {
        log('error', `Could not set the web extension resource URL: ${e.message}`);
        log('error', 'Web extensions still fail to install with a local 403.');
    }

    // Give the page the extension recommendations, which reach it the same way and
    // for the same reason: the product the workbench consults is inlined into its
    // bundle at build time, and the three-key product this server hands the page at
    // runtime does not carry them.
    //
    // Merged under `productConfiguration` rather than set over it. The page deep
    // merges that object into the inlined product, so an entry added here joins the
    // built one instead of replacing it, and an identifier the page already carries
    // is left alone by the membership test below.
    //
    // Deliberately NOT also in branding/product.json, where the trusted-domain list
    // above does live. That list is read by this process too, through the
    // product.json rewrite; recommendations are read only by the page, so a build-time
    // copy would buy nothing and give the two places to drift. It would also have to
    // be added to the locked product.json key set that build-vscode-oss.sh checks.
    // A later build that inlined them anyway would not be seen by the membership
    // test, which reads only the page's settings; the deep merge would then write
    // the same entry over itself, which changes nothing.
    try {
        const added = extendWorkbenchPage(workbenchHtmlPath, RECOMMENDATIONS_MARKER, [
            '\t\t\t\t\tvar product = settings.productConfiguration || {};',
            '\t\t\t\t\tvar have = product.extensionRecommendations || {};',
            `\t\t\t\t\tvar wanted = ${JSON.stringify(EXTENSION_RECOMMENDATIONS)};`,
            '\t\t\t\t\tfor (var id in wanted) {',
            '\t\t\t\t\t\tif (!Object.prototype.hasOwnProperty.call(have, id)) { have[id] = wanted[id]; }',
            '\t\t\t\t\t}',
            '\t\t\t\t\tproduct.extensionRecommendations = have;',
            '\t\t\t\t\tsettings.productConfiguration = product;',
        ]);
        if (added) {
            log('info', 'Extension recommendations given to the workbench page');
        }
    } catch (e) {
        log('error', `Could not add the extension recommendations: ${e.message}`);
        log('error', 'The editor still works; a formatter is just never suggested.');
    }

    // Keep the Chat side bar shut from the first layout.
    //
    // The workbench decides which side bars to open once, while it builds its
    // services, from the configuration it has then. The welcome extension
    // contributes `workbench.secondarySideBar.defaultVisibility: hidden`, but an
    // extension's contributed defaults are registered only after the extension
    // host is up. The browser keeps the defaults registered in one start and
    // replays them at the next, which is why only the first load of a profile
    // falls back to upstream's `visibleInWorkspace` and draws the bar for the
    // seconds until the extension closes it. The construction options'
    // `configurationDefaults` are registered when the browser's default
    // configuration is built, before the layout reads the setting (read from the
    // 1.139.1 bundle, `DefaultConfiguration`'s constructor and its cache of the
    // registered defaults, against the layout state's AUXILIARYBAR_HIDDEN default).
    //
    // The same value the extension contributes, for every device, so where a
    // device ends up does not change; only when the workbench learns it. A profile
    // that has a stored layout keeps it, and a value the user or the page already
    // gave for the key is left alone by the membership test below. The test script
    // checks this against the extension's own package.json so the two cannot drift.
    try {
        const added = extendWorkbenchPage(workbenchHtmlPath, CONFIGURATION_DEFAULTS_MARKER, [
            '\t\t\t\t\tvar defaults = settings.configurationDefaults || {};',
            "\t\t\t\t\tif (!Object.prototype.hasOwnProperty.call(defaults, 'workbench.secondarySideBar.defaultVisibility')) {",
            "\t\t\t\t\t\tdefaults['workbench.secondarySideBar.defaultVisibility'] = 'hidden';",
            '\t\t\t\t\t}',
            '\t\t\t\t\tsettings.configurationDefaults = defaults;',
        ]);
        if (added) {
            log('info', 'First-layout defaults given to the workbench page');
        }
    } catch (e) {
        log('error', `Could not add the first-layout defaults: ${e.message}`);
        log('error', 'The editor still works; the Chat bar shows until the welcome extension closes it.');
    }

    // Start every page load on the theme it is about to show.
    //
    // Two gaps. On every reload, folder switch and cold start the page paints
    // nothing of its own until the 18 MB workbench.js has loaded and applied a
    // theme, about a second on an API 36 emulator, and the WebView's own
    // background shows through, which is the colour the page before it painted
    // (lastPageColor in DarrenCodeWebView.kt): wrong whenever this page is to
    // show another theme, as a folder with a theme of its own does. And a load
    // that cannot use the theme the workbench stored starts on the web default,
    // the light one, for the one to three seconds until the extensions register.
    // The stored theme is the last window's, one per profile, and is dropped
    // whenever the theme this window is configured for is another: on a fresh
    // install, which has none stored; on the first load after an update that
    // renamed the configured default, which is read from a cache holding the old
    // name until then; in a folder whose own settings name another theme than
    // the window before it showed; and in any folder entered from one like that.
    //
    // Which theme a window shows is the user's unless the settings of the folder
    // or workspace it opens name one, so the script reads that file first, the
    // folder's .vscode/settings.json or the workspace file, through the server's
    // /vscode-remote-resource. Synchronously, because both things it does with
    // the answer have to be done before the page goes on: the root has to be
    // coloured before the first paint, and the workbench reads its configuration
    // element once, when workbench.js runs. The request is one more round trip
    // to the server on this device per load, ahead of the stylesheet, and for a
    // folder without a settings file one more line in server.log, "File not
    // found:" and the file's path, which the server prints for every file it
    // cannot find.
    // The text goes to the workbench as initialWorkspaceSettings (patch 0027),
    // which its configuration starts from. Without it a remote folder's
    // configuration held the folder's own settings only as the copy its last
    // load cached, so a folder opened for the first time showed the user's
    // theme, and gave every other setting of its own to the user's, until the
    // file had been read through the remote file system: 8.5 to 20.6 s into the
    // load on an API 36 emulator.
    //
    // The look a load starts on is recorded per folder or workspace, as the
    // workbench records its own splash, the one for the whole app, in
    // localStorage: the base theme, which the workbench writes as a class of
    // its element, and the colours of each part, read back from what the
    // workbench shows, so a folder's own customizations, Peacock's bar colours
    // among them, are kept with it; and for a folder whose settings name a
    // theme, that name. A folder whose settings name a theme starts on its own
    // record when that was taken under the same name, and otherwise on that
    // theme's look among the server's own themes (builtInThemeLooks above),
    // which a folder opened for the first time, or for the first time since
    // this script came with an update, has to start on.
    // Any other window starts on the record of the window shown most recently
    // that follows the user's theme, which is that theme as it is now. Before
    // the script has recorded any window it starts on the workbench's splash,
    // the last window's look; once it has recorded only windows with a theme of
    // their own, that splash is one of theirs, and it starts on the dark default
    // this app configures, as a fresh install does. Whichever it is colours the
    // root before the first paint.
    //
    // The same look is handed to the workbench as initialColorTheme, which it
    // uses only when its stored theme is unusable, so it can always be handed:
    // where the stored theme is the one this window is configured for, it is
    // kept. With nothing to start on, that is the dark default. Nothing is
    // handed for a theme of the folder's own that the script has no look for,
    // one an installed extension contributes on the folder's first load, where
    // the workbench starts on its own default as upstream does. Hex colours only,
    // because the workbench parses each one with Color.fromHex, which turns
    // anything else into red, and a theme can hold a translucent colour, written
    // as rgba(). Always with a colours object, an empty one included: without it
    // the workbench colours the theme it starts on from the light map of "Light
    // 2026", the web build's own default, which is the setting's value until the
    // extensions register.
    //
    // Nothing is handed over when the device has switched between light and dark
    // since the last load. With window.autoDetectColorScheme on, the stored theme
    // is unusable on exactly that load because the workbench is following the
    // device, and the type it picks for itself is then the right one, where the
    // record holds the other. The page cannot read that setting, so the switch is
    // what this goes by, and each load records the device's mode for the next one
    // to compare. The root is still coloured from the record, which is right for
    // everyone the setting does not apply to. The first load this script runs has
    // no mode to compare, so with the setting on and the device switched since the
    // last session, it starts on the old mode's theme until the extensions
    // register.
    //
    // The root shows again after the first paint. When the window grows, as it
    // does when the soft keyboard goes down, the space given back shows the root
    // until the workbench has laid itself out again, a tenth of a second or more
    // on an API 36 emulator: the usual case when a folder is opened from a box
    // that had the keyboard up. So the root follows the theme the workbench shows
    // rather than keeping the one the page started on, and the record is taken
    // from the same reading. Where the page has not painted at the new size at
    // all, as below the last frame that a reload or a folder opened that way
    // holds until the next page paints, what shows is the window behind the
    // view, so each colour the root is given is also posted to the app, which
    // gives that window the colour and the bars on it icons that read on it
    // (addPageColorListener in DarrenCodeWebView.kt). A theme change adds,
    // removes, or rewrites a style or link element in the head, so the observer
    // ignores other head mutations such as window title updates and only reads
    // the workbench's colours when a stylesheet element changes. Storage is
    // written on a load's first reading and then only when what it records
    // changed, and a colour is posted only when it changed. Taking the colour
    // as the page is left was tried and is too late: the keyboard starts to go
    // down before the workbench navigates.
    //
    // Twenty folders are kept, the most recently shown, so the record cannot grow
    // into the storage the workbench's sealed secrets share. A window whose
    // settings file could not be read, whose address names it by a URI rather than
    // a path, or whose request failed, starts as one following the user's theme
    // would and is not recorded, since whether it follows the user's theme is not
    // known. Loads that still start on the wrong colour: a folder naming a theme
    // of an installed extension, on its first load or its first after twenty other
    // folders were shown, which takes the user's colour and, where the workbench
    // cannot use its stored theme, its light default until the extensions
    // register; a window following the user's theme while every window recorded
    // has a theme of its own, which happens once after the update when the first
    // window it opens has one and after twenty such windows in a row, and which
    // starts on the dark default whatever the user's theme, so under a light one
    // it is dark until the workbench paints and, where the workbench cannot use
    // its stored theme, until the extensions register; the first window after
    // the update when it follows the user's theme and the window shown last
    // before the update had a theme of its own, which starts on that theme, from
    // the workbench's splash, until the extensions register, and is rare because
    // MainActivity reopens the folder last open; a load after the device
    // switched, as above, which is handed nothing with the setting off as well;
    // with the setting on, the first load of a folder naming a theme of its own,
    // which starts on that theme where the workbench shows the one it picks for
    // the device's mode; and the first window after the user's theme changed in a
    // folder with a theme of its own, by an edit of the user's settings rather
    // than the theme picker, which writes the folder's, since the record of the
    // user's theme is then older than the theme. A record keeps the colours its
    // folder showed, that folder's own customizations included, so a load started
    // on another folder's record starts on those too: the blank page takes its
    // editor colour, and a workbench that takes the record as its starting theme
    // shows the parts that folder coloured in its colours until the extensions
    // register.
    //
    // Anything that throws in here leaves the page as upstream ships it.
    try {
        // A function, so the theme files are read only when the page is given the
        // script, once per extraction, and not on the way to every server start.
        const added = extendWorkbenchPage(workbenchHtmlPath, INITIAL_THEME_MARKER, () => {
            const looks = builtInThemeLooks(path.join(REH_DIR, 'extensions'));
            return [
                '\t\t\t\t\tvar query = new URLSearchParams(location.search);',
                "\t\t\t\t\tvar kind = '', where = '';",
                "\t\t\t\t\tquery.forEach(function (value, key) {",
                "\t\t\t\t\t\tif (key === 'folder' || key === 'workspace' || key === 'ew') { kind = key; where = key === 'ew' ? '' : value; }",
                "\t\t\t\t\t});",
                "\t\t\t\t\tvar named = where ? undefined : '';",
                "\t\t\t\t\tif (where.charAt(0) === '/') {",
                '\t\t\t\t\t\ttry {',
                "\t\t\t\t\t\t\tvar file = kind === 'folder' ? where.replace(/\\/$/, '') + '/.vscode/settings.json' : where;",
                '\t\t\t\t\t\t\tvar request = new XMLHttpRequest();',
                "\t\t\t\t\t\t\trequest.open('GET', '/vscode-remote-resource?path=' + encodeURIComponent(file), false);",
                '\t\t\t\t\t\t\trequest.send();',
                '\t\t\t\t\t\t\tvar text = request.status === 200 ? request.responseText : request.status === 404 ? null : undefined;',
                "\t\t\t\t\t\t\tif (text !== undefined) { settings.initialWorkspaceSettings = text; named = ''; }",
                '\t\t\t\t\t\t\tif (text) {',
                // Neither pattern can fail once it has met its opener: a string or a
                // comment left open takes the rest of the text, so a file cut off in the
                // middle is one pass. Required to close, they were tried again at every
                // later quote and comment opener, which is quadratic in such a file.
                "\t\t\t\t\t\t\t\tvar keep = function (match, string) { return string || ''; };",
                '\t\t\t\t\t\t\t\tvar json = text.replace(/^\\uFEFF/, \'\')',
                '\t\t\t\t\t\t\t\t\t.replace(/("(?:[^"\\\\]|\\\\[\\s\\S])*"?)|\\/\\/[^\\n]*|\\/\\*[\\s\\S]*?(?:\\*\\/|$)/g, keep)',
                '\t\t\t\t\t\t\t\t\t.replace(/("(?:[^"\\\\]|\\\\[\\s\\S])*"?)|,(?=\\s*[}\\]])/g, keep);',
                '\t\t\t\t\t\t\t\tvar parsed = /\\S/.test(json) ? JSON.parse(json) : {};',
                "\t\t\t\t\t\t\t\tvar value = ((kind === 'folder' ? parsed : parsed.settings) || {})['workbench.colorTheme'];",
                "\t\t\t\t\t\t\t\tnamed = typeof value === 'string' ? value : '';",
                '\t\t\t\t\t\t\t}',
                '\t\t\t\t\t\t} catch (e) { named = undefined; }',
                '\t\t\t\t\t}',
                "\t\t\t\t\tvar seen = JSON.parse(localStorage.getItem('darrencode-folder-themes')) || {};",
                '\t\t\t\t\tvar keys = Object.keys(seen), mine = seen[where];',
                "\t\t\t\t\tvar shared = JSON.parse(localStorage.getItem('monaco-parts-splash'));",
                '\t\t\t\t\tvar user = seen[keys.filter(function (k) { return !seen[k].own; }).pop()] || (keys.length ? undefined : shared);',
                `\t\t\t\t\tvar themes = ${JSON.stringify(looks)}, renamed = ${JSON.stringify(RENAMED_THEMES)};`,
                '\t\t\t\t\tvar own = !!named;',
                '\t\t\t\t\tvar look = own ? (mine && mine.own && mine.name === named ? mine : themes[renamed[named] || named]) : undefined;',
                '\t\t\t\t\tvar splash = look || user || {};',
                '\t\t\t\t\tvar info = splash.colorInfo || {};',
                `\t\t\t\t\tvar types = ${JSON.stringify(SPLASH_THEME_TYPES)}, type = types[splash.baseTheme] || 'dark';`,
                `\t\t\t\t\tvar ids = ${JSON.stringify(SPLASH_COLOR_IDS)};`,
                '\t\t\t\t\tvar hex = /^#[0-9a-f]{6}([0-9a-f]{2})?$/i;',
                "\t\t\t\t\tvar mode = function () { return matchMedia('(prefers-color-scheme: dark)').matches ? 'dark' : 'light'; };",
                "\t\t\t\t\tvar scheme = mode(), last = localStorage.getItem('darrencode-device-scheme');",
                "\t\t\t\t\tlocalStorage.setItem('darrencode-device-scheme', scheme);",
                "\t\t\t\t\tvar blank = type === 'light' || type === 'hcLight' ? '#ffffff' : '#1e1e1e';",
                `\t\t\t\t\tvar sink = window.${PAGE_COLOR_OBJECT}, told;`,
                '\t\t\t\t\tvar paint = function (color) {',
                '\t\t\t\t\t\tdocument.documentElement.style.backgroundColor = color;',
                '\t\t\t\t\t\tif (sink && color !== told) { told = color; sink.postMessage(color); }',
                '\t\t\t\t\t};',
                '\t\t\t\t\tpaint(hex.test(info.background) ? info.background : blank);',
                '\t\t\t\t\tif (!settings.initialColorTheme && (last === null || last === scheme) && (look || !own)) {',
                '\t\t\t\t\t\tvar colors = {};',
                '\t\t\t\t\t\tfor (var key in ids) { if (hex.test(info[key])) { colors[ids[key]] = info[key]; } }',
                '\t\t\t\t\t\tsettings.initialColorTheme = { themeType: type, colors: colors };',
                '\t\t\t\t\t}',
                '\t\t\t\t\tvar written, synced = false;',
                "\t\t\t\t\tvar tag = function (n) { return n && n.tagName ? String(n.tagName).toUpperCase() : ''; };",
                "\t\t\t\t\tvar isSheet = function (n) { var t = tag(n); return t === 'STYLE' || t === 'LINK'; };",
                '\t\t\t\t\tvar affectsTheme = function (mutations) {',
                '\t\t\t\t\t\tfor (var i = 0; i < mutations.length; i++) {',
                '\t\t\t\t\t\t\tvar m = mutations[i];',
                '\t\t\t\t\t\t\tif (!m) { continue; }',
                "\t\t\t\t\t\t\tif (tag(m.target) === 'STYLE' || (m.type === 'characterData' && tag(m.target && m.target.parentNode) === 'STYLE')) { return true; }",
                '\t\t\t\t\t\t\tif (m.addedNodes) { for (var j = 0; j < m.addedNodes.length; j++) { if (isSheet(m.addedNodes[j])) { return true; } } }',
                '\t\t\t\t\t\t\tif (m.removedNodes) { for (var k = 0; k < m.removedNodes.length; k++) { if (isSheet(m.removedNodes[k])) { return true; } } }',
                '\t\t\t\t\t\t}',
                '\t\t\t\t\t\treturn false;',
                '\t\t\t\t\t};',
                '\t\t\t\t\tnew MutationObserver(function (mutations) {',
                '\t\t\t\t\t\tif (synced && !affectsTheme(mutations)) { return; }',
                "\t\t\t\t\t\tvar wb = document.querySelector('.monaco-workbench');",
                '\t\t\t\t\t\tvar style = wb && getComputedStyle(wb);',
                "\t\t\t\t\t\tvar now = style ? style.getPropertyValue('--vscode-editor-background').trim() : '';",
                '\t\t\t\t\t\tif (!now) { return; }',
                '\t\t\t\t\t\tsynced = true;',
                '\t\t\t\t\t\tpaint(now);',
                '\t\t\t\t\t\tvar base = Object.keys(types).filter(function (t) { return wb.classList.contains(t); })[0];',
                '\t\t\t\t\t\tvar shown = { baseTheme: base, colorInfo: { background: now } };',
                "\t\t\t\t\t\tfor (var key in ids) { shown.colorInfo[key] = style.getPropertyValue('--vscode-' + ids[key].replace(/\\./g, '-')).trim(); }",
                '\t\t\t\t\t\tvar entry = JSON.stringify(shown);',
                '\t\t\t\t\t\tif (entry === written || named === undefined) { return; }',
                '\t\t\t\t\t\twritten = entry;',
                '\t\t\t\t\t\tif (own) { shown.own = true; shown.name = named; }',
                '\t\t\t\t\t\tdelete seen[where];',
                '\t\t\t\t\t\tseen[where] = shown;',
                '\t\t\t\t\t\tvar kept = Object.keys(seen);',
                '\t\t\t\t\t\tif (kept.length > 20) { delete seen[kept[0]]; }',
                "\t\t\t\t\t\ttry { localStorage.setItem('darrencode-folder-themes', JSON.stringify(seen)); } catch (e) { /* full: only the record is lost */ }",
                '\t\t\t\t\t}).observe(document.head, { childList: true, subtree: true, characterData: true });',
            ];
        });
        if (added) {
            log('info', 'The workbench page starts on the last theme');
        }
    } catch (e) {
        log('error', `Could not give the workbench page its starting theme: ${e.message}`);
        log('error', 'The editor still works; a page load may show another theme for a moment first.');
    }

    // Build server arguments.
    //
    // No connection-token flag of any kind, and that absence is the security
    // property rather than an omission. With none of --without-connection-token,
    // --connection-token or --connection-token-file present, the server reads
    // <server-data-dir>/data/token -- not <user-data-dir>/token, because
    // server.main.ts rewrites the user-data path to <server-data-dir>/data
    // before the token resolver sees it -- generates one with crypto.randomUUID
    // if it is absent, writes it back with mode 0600, and then requires it on
    // editor routes except /version, /delay-shutdown and /callback. The callback
    // is reached by the system browser at the end of an OAuth redirect and carries
    // neither cookie nor token. The bounded /darrencode-server-proof/<nonce> route
    // also precedes that check and returns only a per-run keyed challenge response.
    // Passing --connection-token-file here instead would be
    // worse in a specific way: the forwarding list below is a whitelist, so an
    // unlisted flag is dropped silently and the server would run wide open with
    // nothing in the log to say so.
    const serverArgs = [
        rehEntryPoint,
        '--host', HOST,
        '--port', String(PORT),
        '--accept-server-license-terms',
        // Stops the server pointing BROWSER at a script that cannot run.
        //
        // Without the flag the extension host is handed
        // BROWSER=<appRoot>/bin/helpers/browser.sh, and every Node helper that
        // opens a browser prefers $BROWSER over anything else. That script is a
        // shebang file under filesDir, which SELinux refuses to execve, and it
        // execs a `$ROOT/node` the packaged tree does not carry, so it could never
        // have worked. Leaving it set means the helpers stop at a dead end instead
        // of falling through to `xdg-open`, which is the name this build now
        // answers to through the execution trampoline.
        '--without-browser-env-var',
        // Without this every folder opens in Restricted Mode, which blocks most
        // extensions from activating.
        //
        // The security.workspace.trust.enabled setting cannot do it, and for two
        // reasons rather than one. The setting is registered with
        // ConfigurationScope.APPLICATION, and the remote side contributes only
        // REMOTE_MACHINE_SCOPES: MACHINE, WINDOW, RESOURCE, LANGUAGE_OVERRIDABLE,
        // MACHINE_OVERRIDABLE (configuration.ts:387), so an application-scoped
        // setting is ignored here whatever file it is in. Separately, until
        // 2026-08-12 the file this app wrote was not read at all: the workbench
        // takes remote settings from <server-data-dir>/data/Machine/settings.json
        // (server.main.ts:39-40, environmentService.ts:86,
        // remoteAgentEnvironmentImpl.ts:112), and we were writing a sibling
        // User/settings.json. Fixing the path made every other default take
        // effect; it does not make this one work.
        // isWorkspaceTrustEnabled() checks environmentService.disableWorkspaceTrust
        // before it consults the configuration at all, so the flag is the only
        // route that works, and webClientServer passes it through to the web
        // client as enableWorkspaceTrust.
        //
        // Deliberate trade-off, not an oversight: the default workspace is the
        // user's own projects directory inside the app sandbox, where a trust
        // prompt asks about files they created themselves on their own device.
        // What this accepts is that an open folder runs its own configuration:
        // the bundled ESLint extension loads and executes its eslint.config.js.
        // The editor server does not ask; the app does, before the folder is
        // opened (see the last paragraph).
        //
        // It cannot be decided per folder from here, and that is a fact about
        // where the flag is read rather than a shortcut taken in this file. The
        // server parses it once at spawn and answers every page load from that
        // single value -- `enableWorkspaceTrust: !args["disable-workspace-trust"]`
        // in vscode-reh/out/server-main.js -- while this app spawns the server
        // before any folder has been chosen and switches folders by navigating
        // the same WebView on the same port. Following the folder would mean
        // restarting the server on every switch, which throws away the session
        // that reused port exists to keep. The place with both the folder and a
        // user to ask is the Android side, and the app asks there: the request
        // that would open a folder it has not been told to trust is held, and
        // the person is asked once before the workbench is served for it (see
        // WorkspaceGate in the app). A yes is remembered per folder; this flag
        // only decides whether the extensions run in a folder that is open.
        //
        // And the flag buys more than convenience: dbaeumer.vscode-eslint and
        // ms-python.python both declare `untrustedWorkspaces.supported: false`
        // in their manifests, so without it neither activates at all, for the
        // user's own projects directory just as much as for a device folder.
        '--disable-workspace-trust',
        // Lets ms-python.python, ms-toolsai.jupyter, and ms-toolsai.jupyter-renderers use the
        // proposed APIs their manifests declare. The workbench strips them from every extension the
        // server does not name, which Microsoft's builds avoid with a list in product.json, failing
        // activation (testObserver, notebookKernelSource) and dropping notebook static preloads
        // (contribNotebookStaticPreloads). Always with an id: the bare flag turns the check off
        // for every extension.
        '--enable-proposed-api', 'ms-python.python',
        '--enable-proposed-api', 'ms-toolsai.jupyter',
        '--enable-proposed-api', 'ms-toolsai.jupyter-renderers',
        '--log', LOG_LEVEL
    ];

    if (SOCKET_PATH) serverArgs.push('--socket-path', SOCKET_PATH);

    // Forward relevant CLI args
    ['extensions-dir', 'user-data-dir', 'server-data-dir', 'logsPath'].forEach(key => {
        if (args[key]) serverArgs.push(`--${key}`, args[key]);
    });

    // Launch server
    const { fork } = require('child_process');

    // The DNS proxy is preloaded INTO the child rather than started here, and
    // the child binds it and sets its own HTTP(S)_PROXY. This process is
    // SIGKILLed as a matter of routine and the child survives it holding the
    // port, which is the case ProcessManager adopts on the next launch; a proxy
    // bound here died with this process and left that survivor pointing at a
    // closed port for its whole session, with nothing able to change the
    // environment of a process already running. See dns-proxy.js for the rest.
    //
    // `--require` costs no extra process. It would ride into every helper the
    // editor server forks, because fork passes execArgv on by default and the
    // server hands it to `new Worker` as well, so the module takes both the
    // option and the flag back out of that process before anything else runs;
    // see the self-start block at the bottom of dns-proxy.js.
    //
    // The file is loaded here before it is asked for over there, and existing is
    // not the property that matters. A `--require` module that does not parse, or
    // that throws while it is being evaluated, stops the child loading its main
    // script at all: a truncated dns-proxy.js would then cost the app its editor
    // server, where the contract is that it costs musl clients their DNS and
    // nothing else. Loading it here proves it parses and does nothing further --
    // the self-start block at the bottom of that file gates on
    // DARRENCODE_DNS_PROXY, which is set on the child's environment below and
    // never on this process's.
    //
    // One token, not `--require` followed by the path. process-monitor.js names
    // a process by the first argument that is not an option, so a path standing
    // on its own becomes the editor server's identity: its row in the process
    // tree and the status bar tooltip both read `libnode.so dns-proxy.js`, which
    // is the very confusion that naming rule was written to end. Attached to the
    // option it stays an option, and the row names server-main.js again.
    const childEnv = { ...process.env };
    const execArgv = [...process.execArgv];
    const dnsProxyPath = path.join(SERVER_DIR, 'dns-proxy.js');
    try {
        require(dnsProxyPath);
        execArgv.push(`--require=${dnsProxyPath}`);
        childEnv.DARRENCODE_DNS_PROXY = '1';
    } catch (e) {
        log('warn', `dns-proxy not usable at ${dnsProxyPath} (${e.message}); ` +
            'musl clients will not resolve names');
    }

    // The process monitor is preloaded into the editor server for the same
    // reason as dns-proxy.js: this bootstrap is SIGKILLed routinely while the
    // forked editor server survives and is adopted on the next launch. Running
    // the monitor in the bootstrap left TMPDIR/darrencode-processes.json stale
    // for the rest of an adopted session. Loading it here first proves it
    // parses without starting a scan (its self-start block gates on
    // DARRENCODE_PROCESS_MONITOR, set only on childEnv), and passing one
    // `--require=<path>` token keeps process-monitor.js naming the row
    // server-main.js.
    // Clear any inherited flag from this process's own environment before
    // requiring process-monitor.js so the parse check never triggers its
    // self-start branch inside the bootstrap and creates a second writer.
    delete process.env.DARRENCODE_PROCESS_MONITOR;
    delete childEnv.DARRENCODE_PROCESS_MONITOR;
    const monitorPath = path.join(SERVER_DIR, 'process-monitor.js');
    try {
        require(monitorPath);
        execArgv.push(`--require=${monitorPath}`);
        childEnv.DARRENCODE_PROCESS_MONITOR = '1';
    } catch (e) {
        log('warn', `process-monitor not usable at ${monitorPath} (${e.message}); ` +
            'process monitoring will be unavailable');
    }

    // platform-fix.js is in NODE_OPTIONS, which is how this process and the
    // server get it, but VS Code deletes NODE_OPTIONS from the extension host's
    // environment before starting it. The extension host takes the server's
    // execArgv instead, so the preload rides there as well; it is what lets the
    // Jupyter extension signal the processes its kernels started. Not loaded
    // here first the way dns-proxy.js is: NODE_OPTIONS already preloaded this
    // same file into this process, so one that does not load has stopped the
    // app before this line runs.
    execArgv.push(`--require=${path.join(SERVER_DIR, 'platform-fix.js')}`);

    // Shutting down means the editor server too, and this is the only side that
    // holds a handle on it.
    //
    // ProcessManager sends this SIGTERM, waits GRACEFUL_STOP_TIMEOUT_MS and then
    // force-kills THIS process; Java's destroyForcibly signals one pid, and
    // fork() sets no PDEATHSIG, so a child still unwinding when that second
    // elapsed was left running with no service, no notification and no way for
    // the user to end it, after a Stop that reported success. Escalating from
    // here closes it: the timer has to fire inside that window or never, which is
    // why it is well under the second ProcessManager allows, and
    // scripts/test-server-bootstrap.js reads that constant and refuses a delay
    // that is not.
    //
    // Registered before fork(), so no Stop can fall between the two. A SIGTERM
    // before this line ends this process by the default action, with no child
    // yet; one after it waits in the event loop until this script's synchronous
    // part has forked the child and written its note. Registered after fork(), a
    // Stop in between met the default action, which forwards nothing, and left
    // the child just forked running with no note.
    //
    // Unref'd so it cannot hold this process open on its own; the child's exit
    // handler below calls process.exit long before it matters.
    let server = null;
    process.on('SIGTERM', () => {
        log('info', 'Received SIGTERM, shutting down...');
        // No child yet: leave with the status the default action gives.
        if (!server) process.exit(128 + os.constants.signals.SIGTERM);
        server.kill('SIGTERM');
        const escalate = setTimeout(() => {
            log('warn', 'VS Code Server did not exit; sending SIGKILL');
            server.kill('SIGKILL');
        }, CHILD_KILL_AFTER_SIGTERM_MS);
        if (escalate.unref) escalate.unref();
    });

    server = fork(serverArgs[0], serverArgs.slice(1), {
        env: childEnv,
        execArgv,
        stdio: 'inherit'
    });

    // Who holds the port, recorded from the side that knows.
    //
    // This process can be SIGKILLed while the child it forked keeps running
    // and keeps the socket, routine here, and the reason the Kotlin side
    // adopts a surviving server rather than spawning one that cannot bind.
    // But the survivor is anonymous to the next launch: the Process handle
    // died with the parent, and Android denies an app any read of
    // /proc/net/tcp, so the port cannot be mapped back to a pid.
    //
    // So write the pid down while it is still known. The alternative the
    // Kotlin side used was to ask over HTTP whether the port holder accepted
    // our connection token, which meant sending the token to whoever held
    // the port, before knowing whether they were ours. Anything on Android
    // can bind a loopback port; that made the test hand the secret to the one
    // party it was meant to identify.
    //
    // The port is written with the pid on purpose: a stale file from an
    // earlier run on a different port must not vouch for this one.
    const pidFile = path.join(SERVER_DIR, 'editor-server.pid');
    const pidNote = JSON.stringify({
        pid: server.pid, port: PORT, runId: process.env.DARRENCODE_SERVER_RUN_ID,
        ...(SOCKET_PATH ? { socketPath: SOCKET_PATH } : {}),
    });

    const clearPidFile = () => {
        try {
            if (fs.readFileSync(pidFile, 'utf8') === pidNote) {
                fs.unlinkSync(pidFile);
                if (SOCKET_PATH && fs.lstatSync(SOCKET_PATH).isSocket()) fs.unlinkSync(SOCKET_PATH);
            }
        } catch {
            // Already gone, or never written. Either way there is nothing to
            // clean up, and a stale file is handled by the reader anyway.
        }
    };

    // Goes on before the note is written. Node runs it from the event loop, so
    // it cannot run before this script has written the note it clears.
    server.on('exit', (code, signal) => {
        // A killed child reports code === null and the signal separately, and
        // `code || 0` collapsed that to a clean zero -- so a server killed for
        // running out of memory, or by Android's phantom-process limit, was
        // logged as having exited cleanly while the watchdog restarted it. The
        // log then said both, one line apart.
        //
        // 128 + signum is the shell convention, and it is what the Kotlin side
        // already expects: its 137 branch exists to name SIGKILL and could
        // never be reached.
        // Cleared on the child's exit rather than on this process's, because
        // this process being killed is exactly the case the file exists for.
        clearPidFile();
        if (signal) {
            const signum = os.constants.signals[signal] || 0;
            log('warn', `VS Code Server killed by ${signal}`);
            process.exit(128 + signum);
        }
        log('info', `VS Code Server exited with code ${code}`);
        process.exit(code ?? 0);
    });

    try {
        const tmp = pidFile + '.tmp';
        fs.writeFileSync(tmp, pidNote);
        fs.renameSync(tmp, pidFile);
    } catch (e) {
        // Not fatal: adoption is an optimisation, and its absence costs a
        // restart rather than a session.
        log('warn', 'Could not record the editor server pid: ' + e.message);
    }

    server.on('error', (err) => {
        log('error', `Failed to start VS Code Server: ${err.message}`);
        process.exit(1);
    });
}
