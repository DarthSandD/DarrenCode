#!/usr/bin/env python3
"""Export, verify, and restore StyxRoom state for DarrenCode.

StyxRoom state lives in ~/.styxroom in the phone Linux home. That path is
what android/app/src/main/assets/server.js uses: the startBundledSuperHive
section creates os.homedir() + '.styxroom' and the StyxRoom CLI keeps its
SQLite database and state files there. The exact database filename is not
named anywhere in this repo (the vendored bundle is not unpacked here), so
this script backs up the whole directory and snapshots every SQLite file it
finds, instead of guessing one filename.

Model: full-state snapshot, not row-level merge. One export is one
self-contained .tar.gz with a manifest. Restore replaces local state with the
backup, after checks, and keeps a safety copy of what was there. Last backup
wins; restore refuses to overwrite newer local state unless --force is given.
Restore is atomic: the backup is first copied into a staging directory next
to the live state dir and fully verified there, and only then swapped into
place. A failure at any point before the swap leaves the live state
untouched; a failure during the swap moves the prior state back.

Safety rules this script follows:
- A live SQLite database is never copied file by file. Each database is
  snapshotted with the sqlite3 backup API, which gives a consistent copy
  even while the Hive server is running, so export does not need a stop.
- Stale write-ahead log files (-wal, -shm, -journal) are excluded from the
  archive. The backup API folds committed WAL data into the snapshot, and a
  stale WAL from another machine would only corrupt a restore.
- Restore runs only when the Hive server is not answering GET /health on its port, and
  only after the archive passes checksum and integrity checks.
- launcher.log is excluded. It is an append-only launcher log, not memory
  or knowledge, and it grows without bound.

Usage (run in the phone Linux layer, or on any machine holding the state):
  python3 superhive_backup.py export --out ~/styxroom-backup.tar.gz
  python3 superhive_backup.py verify --archive ~/styxroom-backup.tar.gz
  python3 superhive_backup.py restore --archive ~/styxroom-backup.tar.gz

Standard library only. No network, no credentials, no third-party packages.
"""

import argparse
import hashlib
import json
import os
import shutil
import socket
import sqlite3
import sys
import tarfile
import tempfile
import urllib.request
from datetime import datetime, timezone

FORMAT_VERSION = 1
ARCHIVE_PREFIX = "styxroom-backup"
DEFAULT_STATE_DIR = os.path.join(os.path.expanduser("~"), ".styxroom")


def _default_port():
    """StyxRoom port from the environment, or 8787 when it is not a number."""
    try:
        return int(os.environ.get("SUPERHIVE_PORT", "8787"))
    except ValueError:
        return 8787


DEFAULT_PORT = _default_port()
DB_SUFFIXES = (".db", ".sqlite", ".sqlite3")
WAL_SUFFIXES = ("-wal", "-shm", "-journal")
EXCLUDED_NAMES = {"launcher.log"}
EXCLUDED_SUFFIXES = (".tmp",)
MANIFEST_NAME = "manifest.json"


def utc_now():
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def sqlite_uri(path):
    """Read-only SQLite URI for a path, with ? # % and friends escaped.

    A bare "file:<path>?mode=ro" string breaks on a filename holding ? or #:
    SQLite reads the first ? as the start of the query string, opens a
    different (empty) database, and the snapshot comes back with zero tables
    and zero rows while every check still passes. Quoting the path keeps the
    filename intact.
    """
    return "file:" + urllib.request.pathname2url(os.path.abspath(path)) + "?mode=ro"


def safe_extract(archive_path, dest):
    """Extract an archive without letting a member escape dest.

    The "data" filter rejects absolute paths and .. members, so a crafted
    archive cannot write outside the staging directory on verify or restore.
    """
    with tarfile.open(archive_path, "r:gz") as archive:
        archive.extractall(dest, filter="data")


def sha256_file(path):
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def is_database_file(name):
    lower = name.lower()
    if lower.endswith(WAL_SUFFIXES):
        return False
    return lower.endswith(DB_SUFFIXES)


def snapshot_database(source_path, dest_path):
    """Consistent snapshot of one SQLite file via the backup API.

    Returns (tables, total_rows). Raises on any integrity failure.
    """
    source = sqlite3.connect(sqlite_uri(source_path), uri=True)
    dest = sqlite3.connect(dest_path)
    try:
        source.backup(dest)
    finally:
        source.close()
    try:
        rows = dest.execute("PRAGMA integrity_check").fetchall()
        if [row[0] for row in rows] != ["ok"]:
            raise ValueError("integrity_check failed for %s: %s" % (source_path, rows))
        tables = {}
        total = 0
        for (name,) in dest.execute(
            "SELECT name FROM sqlite_master WHERE type = 'table'"
            " AND name NOT LIKE 'sqlite_%' ORDER BY name"
        ).fetchall():
            count = dest.execute('SELECT COUNT(*) FROM "%s"' % name).fetchone()[0]
            tables[name] = count
            total += count
        return tables, total
    finally:
        dest.close()


def collect_state_files(state_dir):
    """All files under the state dir, minus excluded logs, temp, and WAL sidecars."""
    found = []
    for root, _dirs, names in os.walk(state_dir):
        for name in sorted(names):
            if name in EXCLUDED_NAMES or name.endswith(EXCLUDED_SUFFIXES):
                continue
            if name.endswith(WAL_SUFFIXES):
                continue
            found.append(os.path.join(root, name))
    return sorted(found)


def build_manifest(state_dir, staged, device, superhive_version):
    entries = []
    databases = {}
    for path in collect_state_files(state_dir):
        rel = os.path.relpath(path, state_dir)
        staged_path = os.path.join(staged, rel)
        os.makedirs(os.path.dirname(staged_path) or staged, exist_ok=True)
        if is_database_file(os.path.basename(path)):
            tables, total = snapshot_database(path, staged_path)
            databases[rel] = {"tables": tables, "total_rows": total}
        else:
            shutil.copy2(path, staged_path)
        entries.append(
            {
                "path": rel,
                "size": os.path.getsize(staged_path),
                "sha256": sha256_file(staged_path),
            }
        )
    manifest = {
        "format_version": FORMAT_VERSION,
        "created_utc": utc_now(),
        "device": device,
        "superhive_version": superhive_version,
        "state_dir": state_dir,
        "databases": databases,
        "files": entries,
    }
    with open(os.path.join(staged, MANIFEST_NAME), "w", encoding="utf-8") as handle:
        json.dump(manifest, handle, indent=2, sort_keys=True)
        handle.write("\n")
    return manifest


def read_manifest(staged):
    with open(os.path.join(staged, MANIFEST_NAME), encoding="utf-8") as handle:
        manifest = json.load(handle)
    if manifest.get("format_version") != FORMAT_VERSION:
        raise ValueError(
            "unsupported manifest format_version: %r" % manifest.get("format_version")
        )
    return manifest


def check_archive_contents(staged, manifest):
    """Checksum every archived file and integrity-check every database.

    Returns the manifest. Raises on the first failure.
    """
    for entry in manifest["files"]:
        rel = entry["path"]
        if os.path.isabs(rel) or ".." in rel.replace("\\", "/").split("/"):
            raise ValueError("manifest path escapes the archive: %s" % rel)
        path = os.path.join(staged, entry["path"])
        if not os.path.isfile(path):
            raise ValueError("archived file missing: %s" % entry["path"])
        actual_size = os.path.getsize(path)
        if actual_size != entry["size"]:
            raise ValueError(
                "size mismatch for %s: manifest %d, actual %d"
                % (entry["path"], entry["size"], actual_size)
            )
        actual_hash = sha256_file(path)
        if actual_hash != entry["sha256"]:
            raise ValueError("sha256 mismatch for %s" % entry["path"])
    for rel, recorded in manifest.get("databases", {}).items():
        if os.path.isabs(rel) or ".." in rel.replace("\\", "/").split("/"):
            raise ValueError("manifest path escapes the archive: %s" % rel)
        path = os.path.join(staged, rel)
        conn = sqlite3.connect(sqlite_uri(path), uri=True)
        try:
            rows = conn.execute("PRAGMA integrity_check").fetchall()
            if [row[0] for row in rows] != ["ok"]:
                raise ValueError("integrity_check failed for %s: %s" % (rel, rows))
            for table, expected in recorded["tables"].items():
                actual = conn.execute(
                    'SELECT COUNT(*) FROM "%s"' % table
                ).fetchone()[0]
                if actual != expected:
                    raise ValueError(
                        "row count mismatch for %s.%s: manifest %d, actual %d"
                        % (rel, table, expected, actual)
                    )
        finally:
            conn.close()
    return manifest


def cmd_export(args):
    state_dir = args.state_dir
    if not os.path.isdir(state_dir):
        print("state dir not found: %s" % state_dir, file=sys.stderr)
        print("Nothing to back up. Start StyxRoom once first.", file=sys.stderr)
        return 1
    out_path = args.out
    if out_path is None:
        stamp = utc_now().replace(":", "").replace("-", "")
        out_path = "%s-%s-%s.tar.gz" % (ARCHIVE_PREFIX, args.device, stamp)
    with tempfile.TemporaryDirectory(prefix="superhive-export-") as staged:
        manifest = build_manifest(
            state_dir, staged, args.device, args.superhive_version
        )
        with tarfile.open(out_path, "w:gz") as archive:
            archive.add(staged, arcname=".")
    total_bytes = os.path.getsize(out_path)
    total_rows = sum(db["total_rows"] for db in manifest["databases"].values())
    print("exported %s" % out_path)
    print("  files: %d, archive bytes: %d" % (len(manifest["files"]), total_bytes))
    print("  databases: %d, total rows: %d" % (len(manifest["databases"]), total_rows))
    for rel, info in sorted(manifest["databases"].items()):
        print("    %s: %d rows across %d tables" % (rel, info["total_rows"], len(info["tables"])))
    print("  created: %s (device %s)" % (manifest["created_utc"], manifest["device"]))
    return 0


def cmd_verify(args):
    try:
        with tempfile.TemporaryDirectory(prefix="superhive-verify-") as staged:
            safe_extract(args.archive, staged)
            manifest = check_archive_contents(staged, read_manifest(staged))
    except Exception as exc:
        print("verify failed: %s" % exc, file=sys.stderr)
        return 1
    total_rows = sum(db["total_rows"] for db in manifest["databases"].values())
    print("archive OK: %s" % args.archive)
    print("  files: %d, databases: %d, total rows: %d"
          % (len(manifest["files"]), len(manifest["databases"]), total_rows))
    print("  created: %s (device %s)" % (manifest["created_utc"], manifest["device"]))
    return 0


def server_is_listening(port):
    """True only when StyxRoom itself answers GET /health on the port.

    A bare TCP connect used to count any process holding the port as the
    room, so a stale non-Room holder blocked restore. /health answers
    200 once the room is up and 503 while it is still starting; either
    HTTP answer proves StyxRoom is there. Connection refused / timeout
    means nothing is answering.
    """
    request = urllib.request.Request("http://127.0.0.1:%d/health" % port)
    try:
        with urllib.request.urlopen(request, timeout=1.5) as response:
            response.read()
        return True
    except urllib.error.HTTPError:
        return True
    except Exception:
        return False


def newest_mtime(state_dir):
    """Newest mtime of real state, ignoring the launcher log and SQLite
    sidecars. launcher.log is appended on every server start and the
    -wal/-shm/-journal sidecars are export-excluded scratch, so counting
    them made every phone that had ever run StyxRoom look "newer than
    this backup" and restore refused even after the server was stopped.
    """
    newest = 0.0
    for root, _dirs, names in os.walk(state_dir):
        for name in names:
            if name in EXCLUDED_NAMES:
                continue
            if name.endswith(WAL_SUFFIXES) or name.endswith(EXCLUDED_SUFFIXES):
                continue
            mtime = os.path.getmtime(os.path.join(root, name))
            newest = max(newest, mtime)
    return newest


def cmd_restore(args):
    if server_is_listening(args.port):
        print(
            "StyxRoom is still answering on 127.0.0.1:%d." % args.port,
            file=sys.stderr,
        )
        print("Stop it first (Restore in the StyxRoom panel stops it, or stop the app), then run restore again.",
              file=sys.stderr)
        return 1
    state_dir = args.state_dir
    if os.path.lexists(state_dir) and not os.path.isdir(state_dir):
        print("state path exists and is not a directory: %s" % state_dir,
              file=sys.stderr)
        return 1
    parent = os.path.dirname(os.path.abspath(state_dir))
    stamp = "%s-%d" % (utc_now().replace(":", "").replace("-", ""), os.getpid())
    base = os.path.basename(os.path.abspath(state_dir))
    staging_dir = os.path.join(parent, ".%s.restore-staging-%s" % (base, stamp))
    safety_dir = None
    if os.path.isdir(state_dir) and os.listdir(state_dir):
        safety_dir = "%s.pre-restore-%s" % (state_dir, stamp)
    try:
        with tempfile.TemporaryDirectory(prefix="superhive-restore-") as staged:
            safe_extract(args.archive, staged)
            manifest = check_archive_contents(staged, read_manifest(staged))
            if os.path.isdir(state_dir) and not args.force:
                backup_time = datetime.strptime(
                    manifest["created_utc"], "%Y-%m-%dT%H:%M:%SZ"
                ).replace(tzinfo=timezone.utc).timestamp()
                if newest_mtime(state_dir) > backup_time:
                    print(
                        "Local state in %s is newer than this backup (%s)."
                        % (state_dir, manifest["created_utc"]),
                        file=sys.stderr,
                    )
                    print("Restore would throw away newer memories.",
                          file=sys.stderr)
                    print("Re-run with --force only if that is what you mean.",
                          file=sys.stderr)
                    return 1
            # Build the restored tree in a sibling staging directory and
            # verify it fully BEFORE touching the live state dir. The
            # staging dir is a sibling, so the final swap is a rename on
            # the same filesystem. Any failure here (bad archive, missing
            # file, write error, interrupted copy, failed verification)
            # leaves the live state untouched.
            os.makedirs(parent, exist_ok=True)
            os.makedirs(staging_dir)
            for entry in manifest["files"]:
                source = os.path.join(staged, entry["path"])
                dest = os.path.join(staging_dir, entry["path"])
                os.makedirs(os.path.dirname(dest) or staging_dir, exist_ok=True)
                shutil.copy2(source, dest)
            check_archive_contents(staging_dir, manifest)
        # Swap the verified staging tree into place. The live dir is moved
        # aside first so the staging rename always has a clear target; if
        # the staging rename fails, the prior state is moved back.
        moved_live = False
        try:
            if safety_dir:
                os.rename(state_dir, safety_dir)
                moved_live = True
            elif os.path.isdir(state_dir):
                os.rmdir(state_dir)
            os.rename(staging_dir, state_dir)
        except Exception:
            if moved_live and os.path.isdir(safety_dir) and not os.path.isdir(state_dir):
                os.rename(safety_dir, state_dir)
            raise
    except Exception as exc:
        shutil.rmtree(staging_dir, ignore_errors=True)
        print("restore failed: %s" % exc, file=sys.stderr)
        if safety_dir and os.path.isdir(safety_dir) and not os.path.isdir(state_dir):
            print("Previous state is still at: %s" % safety_dir, file=sys.stderr)
            print("Move it back to %s to recover." % state_dir, file=sys.stderr)
        else:
            print("Previous state in %s was left untouched." % state_dir,
                  file=sys.stderr)
        return 1
    restored = manifest
    total_rows = sum(db["total_rows"] for db in restored["databases"].values())
    print("restored %s into %s" % (args.archive, state_dir))
    print("  files: %d, databases: %d, total rows: %d"
          % (len(restored["files"]), len(restored["databases"]), total_rows))
    if safety_dir:
        print("  previous state kept at: %s" % safety_dir)
        print("  Delete that directory only after StyxRoom starts cleanly.")
    print("  backup created: %s (device %s)"
          % (restored["created_utc"], restored["device"]))
    return 0


def main(argv=None):
    parser = argparse.ArgumentParser(
        description="Export, verify, and restore StyxRoom state (~/.styxroom)."
    )
    sub = parser.add_subparsers(dest="command", required=True)

    p_export = sub.add_parser("export", help="snapshot state into a .tar.gz archive")
    p_export.add_argument("--state-dir", default=DEFAULT_STATE_DIR)
    p_export.add_argument("--out", default=None, help="archive path (default: auto name)")
    p_export.add_argument("--device", default=socket.gethostname(),
                          help="device label recorded in the manifest")
    p_export.add_argument("--superhive-version", default="0.1.0",
                          help="pinned StyxRoom version (see scripts/download-superhive.sh)")
    p_export.set_defaults(func=cmd_export)

    p_verify = sub.add_parser("verify", help="check an archive: checksums, integrity, row counts")
    p_verify.add_argument("--archive", required=True)
    p_verify.set_defaults(func=cmd_verify)

    p_restore = sub.add_parser("restore", help="restore an archive into the state dir")
    p_restore.add_argument("--archive", required=True)
    p_restore.add_argument("--state-dir", default=DEFAULT_STATE_DIR)
    p_restore.add_argument("--port", type=int, default=DEFAULT_PORT,
                           help="StyxRoom port to check before restoring")
    p_restore.add_argument("--force", action="store_true",
                           help="allow overwriting newer local state")
    p_restore.set_defaults(func=cmd_restore)

    args = parser.parse_args(argv)
    return args.func(args)


if __name__ == "__main__":
    raise SystemExit(main())
