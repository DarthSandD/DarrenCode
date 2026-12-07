#!/usr/bin/env python3
"""Round-trip test for superhive_backup.py against a sample database.

Builds a fake ~/.superhive with a sample SQLite database (rooms, messages,
memories), plus a config file, then proves: export, delete the original,
restore, and the data matches. It also proves a failed restore leaves the
prior state intact: a corrupt archive, and a write error mid-copy. No real
user data is touched: everything lives in a temporary directory that is
removed at the end.

Run from this directory:
  python3 test_superhive_backup.py
Exit code 0 means the round trip passed.
"""

import hashlib
import json
import os
import shutil
import socket
import sqlite3
import subprocess
import sys
import tarfile
import tempfile
import threading
import types
from unittest import mock

import superhive_backup

HERE = os.path.dirname(os.path.abspath(__file__))
BACKUP = os.path.join(HERE, "superhive_backup.py")
PASS = "PASS"
FAIL = "FAIL"


def run_cli(*argv):
    result = subprocess.run(
        [sys.executable, BACKUP, *argv],
        capture_output=True, text=True, timeout=120,
    )
    return result


def sha256_file(path):
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def build_sample_state(state_dir):
    """A small stand-in for a real SuperHive state directory."""
    os.makedirs(state_dir, exist_ok=True)
    db_path = os.path.join(state_dir, "hive.db")
    conn = sqlite3.connect(db_path)
    conn.execute("PRAGMA journal_mode=WAL")
    conn.execute("CREATE TABLE rooms (id TEXT PRIMARY KEY, name TEXT, created_at TEXT)")
    conn.execute(
        "CREATE TABLE messages (id INTEGER PRIMARY KEY, room_id TEXT, author TEXT, body TEXT)"
    )
    conn.execute(
        "CREATE TABLE memories (id INTEGER PRIMARY KEY, room_id TEXT, key TEXT, value TEXT)"
    )
    conn.executemany(
        "INSERT INTO rooms VALUES (?, ?, ?)",
        [("room-1", "DarrenCode agents", "2026-12-01T10:00:00Z"),
         ("room-2", "Camellia notes", "2026-12-03T09:30:00Z")],
    )
    conn.executemany(
        "INSERT INTO messages VALUES (?, ?, ?, ?)",
        [(1, "room-1", "claude", "SuperHive is up on 8787."),
         (2, "room-1", "hermes", "Joined the room."),
         (3, "room-2", "claude", "Camellia quality target is GCam parity.")],
    )
    conn.executemany(
        "INSERT INTO memories VALUES (?, ?, ?, ?)",
        [(1, "room-1", "project", "DarrenCode"),
         (2, "room-1", "port", "8787"),
         (3, "room-2", "camera", "Camellia")],
    )
    conn.commit()
    # Leave data in the WAL without a checkpoint, the way a live server does.
    conn.execute("INSERT INTO memories VALUES (4, 'room-2', 'lens', '50mm')")
    conn.commit()
    conn.close()
    with open(os.path.join(state_dir, "config.json"), "w", encoding="utf-8") as handle:
        json.dump({"port": 8787, "host": "127.0.0.1"}, handle)
    # launcher.log must be excluded from the archive, not backed up.
    with open(os.path.join(state_dir, "launcher.log"), "w", encoding="utf-8") as handle:
        handle.write("launcher started\n")


def dump_database(db_path):
    conn = sqlite3.connect("file:%s?mode=ro" % db_path, uri=True)
    try:
        dump = {}
        for (table,) in conn.execute(
            "SELECT name FROM sqlite_master WHERE type = 'table'"
            " AND name NOT LIKE 'sqlite_%' ORDER BY name"
        ).fetchall():
            dump[table] = conn.execute(
                'SELECT * FROM "%s" ORDER BY 1' % table
            ).fetchall()
        return dump
    finally:
        conn.close()


def check(name, condition, detail=""):
    print("%s: %s%s" % (PASS if condition else FAIL, name, (" - " + detail) if detail else ""))
    return bool(condition)


def test_special_filename_state(work):
    """A database filename holding ? or # must back up with its rows intact."""
    state_dir = os.path.join(work, ".superhive-special")
    os.makedirs(state_dir, exist_ok=True)
    for name in ("room?notes.db", "room#2.db"):
        db_path = os.path.join(state_dir, name)
        conn = sqlite3.connect(db_path)
        conn.execute("CREATE TABLE t (x INTEGER)")
        conn.execute("INSERT INTO t VALUES (7)")
        conn.commit()
        conn.close()
    archive = os.path.join(work, "superhive-backup-special.tar.gz")
    result = run_cli("export", "--state-dir", state_dir, "--out", archive,
                     "--device", "test-phone")
    ok = check("export of ? and # filenames exits 0",
               result.returncode == 0, result.stderr.strip())
    if result.returncode == 0:
        with tarfile.open(archive, "r:gz") as tar:
            manifest = json.load(tar.extractfile("./manifest.json"))
        rows = sum(db["total_rows"] for db in manifest["databases"].values())
        ok &= check("? and # databases snapshot with their rows (not empty)",
                    rows == 2, "rows %d" % rows)
        result = run_cli("verify", "--archive", archive)
        ok &= check("verify of special-filename archive exits 0",
                    result.returncode == 0, result.stderr.strip())
    return ok


def test_traversal_archive_refused(work):
    """An archive with a .. member must not write outside the staging dir."""
    import hashlib as _hashlib
    import io as _io
    archive = os.path.join(work, "evil.tar.gz")
    outside = os.path.join(work, "pwned.txt")
    data = b"pwned"
    manifest = {"format_version": 1, "created_utc": "2026-12-07T00:00:00Z",
                "device": "x", "superhive_version": "0.8.0",
                "state_dir": "/tmp", "databases": {},
                "files": [{"path": "../pwned.txt", "size": len(data),
                           "sha256": _hashlib.sha256(data).hexdigest()}]}
    with tarfile.open(archive, "w:gz") as tar:
        info = tarfile.TarInfo("../pwned.txt")
        info.size = len(data)
        tar.addfile(info, _io.BytesIO(data))
        mb = json.dumps(manifest).encode()
        info2 = tarfile.TarInfo("manifest.json")
        info2.size = len(mb)
        tar.addfile(info2, _io.BytesIO(mb))
    result = run_cli("verify", "--archive", archive)
    ok = check("verify refuses a traversal archive",
               result.returncode != 0, result.stdout + result.stderr)
    ok &= check("traversal archive wrote nothing outside staging",
                not os.path.exists(outside))
    return ok


def test_bad_port_env():
    """Importing with a non-numeric SUPERHIVE_PORT must not crash."""
    env = dict(os.environ, SUPERHIVE_PORT="abc")
    result = subprocess.run(
        [sys.executable, "-c", "import superhive_backup"],
        capture_output=True, text=True, timeout=30, env=env, cwd=HERE)
    return check("import with SUPERHIVE_PORT=abc exits 0",
                 result.returncode == 0, result.stderr.strip())


def main():
    ok = True
    work = tempfile.mkdtemp(prefix="superhive-roundtrip-")
    try:
        state_dir = os.path.join(work, ".superhive")
        build_sample_state(state_dir)
        before = dump_database(os.path.join(state_dir, "hive.db"))
        config_before = sha256_file(os.path.join(state_dir, "config.json"))
        archive = os.path.join(work, "superhive-backup-test.tar.gz")

        result = run_cli("export", "--state-dir", state_dir, "--out", archive,
                         "--device", "test-phone")
        ok &= check("export exits 0", result.returncode == 0, result.stderr.strip())
        ok &= check("archive exists", os.path.isfile(archive))
        print(result.stdout.strip())

        with tarfile.open(archive, "r:gz") as tar:
            members = tar.getnames()
        ok &= check("launcher.log excluded", not any("launcher.log" in m for m in members))
        ok &= check("no WAL sidecars archived",
                    not any(m.endswith(("-wal", "-shm", "-journal")) for m in members),
                    ", ".join(members))
        ok &= check("manifest archived", "./manifest.json" in members)

        result = run_cli("verify", "--archive", archive)
        ok &= check("verify exits 0", result.returncode == 0, result.stderr.strip())
        print(result.stdout.strip())

        # Simulate the app being deleted on one phone: remove all state.
        shutil.rmtree(state_dir)
        ok &= check("original deleted", not os.path.exists(state_dir))

        result = run_cli("restore", "--archive", archive, "--state-dir", state_dir,
                         "--port", "18787")
        ok &= check("restore exits 0", result.returncode == 0, result.stderr.strip())
        print(result.stdout.strip())

        after = dump_database(os.path.join(state_dir, "hive.db"))
        ok &= check("row data identical after round trip", before == after,
                    "before %d rows, after %d rows"
                    % (sum(len(v) for v in before.values()),
                       sum(len(v) for v in after.values())))
        ok &= check("WAL row survived (memory id 4)",
                    (4, "room-2", "lens", "50mm") in after["memories"])
        ok &= check("config file identical",
                    sha256_file(os.path.join(state_dir, "config.json")) == config_before)
        ok &= check("launcher.log not restored",
                    not os.path.exists(os.path.join(state_dir, "launcher.log")))

        # Guard: restore must refuse while the server port answers.
        listener = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        listener.bind(("127.0.0.1", 18787))
        listener.listen(1)
        try:
            result = run_cli("restore", "--archive", archive, "--state-dir", state_dir,
                             "--port", "18787")
            ok &= check("restore refuses while server listens",
                        result.returncode != 0, result.stderr.strip().splitlines()[0] if result.stderr else "")
        finally:
            listener.close()

        # Guard: restore must refuse to overwrite newer local state, unless forced.
        with open(os.path.join(state_dir, "newer-note.txt"), "w", encoding="utf-8") as handle:
            handle.write("written after the backup\n")
        result = run_cli("restore", "--archive", archive, "--state-dir", state_dir,
                         "--port", "18787")
        ok &= check("restore refuses newer local state without --force",
                    result.returncode != 0)
        result = run_cli("restore", "--archive", archive, "--state-dir", state_dir,
                         "--port", "18787", "--force")
        ok &= check("restore succeeds with --force", result.returncode == 0,
                    result.stderr.strip())
        after_forced = dump_database(os.path.join(state_dir, "hive.db"))
        ok &= check("data still identical after forced restore", before == after_forced)

        # D5: a corrupt archive must fail restore and leave prior state intact.
        corrupt = os.path.join(work, "corrupt.tar.gz")
        shutil.copyfile(archive, corrupt)
        with open(corrupt, "r+b") as handle:
            handle.seek(100)
            handle.write(b"\x00\x00\x00\x00")
        result = run_cli("restore", "--archive", corrupt, "--state-dir", state_dir,
                         "--port", "18787", "--force")
        ok &= check("corrupt archive restore exits non-zero",
                    result.returncode != 0, result.stderr.strip().splitlines()[-1] if result.stderr else "")
        ok &= check("prior state intact after corrupt archive restore",
                    dump_database(os.path.join(state_dir, "hive.db")) == before
                    and sha256_file(os.path.join(state_dir, "config.json")) == config_before)

        # D5: a write error mid-copy must leave the prior state intact and
        # usable. The copy runs into a staging dir, so the live dir is never
        # touched; fail the second copy to prove the first one is rolled
        # back with it instead of leaving a half-restored state dir.
        calls = {"n": 0}
        real_copy2 = shutil.copy2

        def flaky_copy2(src, dst, *args, **kwargs):
            calls["n"] += 1
            if calls["n"] == 2:
                raise OSError("simulated disk write error mid-copy")
            return real_copy2(src, dst, *args, **kwargs)

        before_failed = set(os.listdir(work))
        with mock.patch("shutil.copy2", side_effect=flaky_copy2):
            rc = superhive_backup.cmd_restore(types.SimpleNamespace(
                archive=archive, state_dir=state_dir, port=18787, force=True))
        ok &= check("mid-copy failure restore returns non-zero", rc != 0,
                    "copy calls: %d" % calls["n"])
        ok &= check("prior state intact after mid-copy failure",
                    dump_database(os.path.join(state_dir, "hive.db")) == before
                    and sha256_file(os.path.join(state_dir, "config.json")) == config_before)
        leftovers = [n for n in os.listdir(work) if "restore-staging" in n]
        ok &= check("no staging dir left behind after failed restore",
                    leftovers == [], ", ".join(leftovers))
        new_safety = [n for n in set(os.listdir(work)) - before_failed
                      if "pre-restore" in n]
        ok &= check("no new safety dir created by failed restore",
                    new_safety == [], ", ".join(new_safety))

        ok &= test_special_filename_state(work)
        ok &= test_traversal_archive_refused(work)
        ok &= test_bad_port_env()

        print("ROUND TRIP: %s" % (PASS if ok else FAIL))
        return 0 if ok else 1
    finally:
        shutil.rmtree(work, ignore_errors=True)


if __name__ == "__main__":
    raise SystemExit(main())
