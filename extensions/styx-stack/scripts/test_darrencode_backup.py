#!/usr/bin/env python3
"""Tests for darrencode_backup.py. Temp directories only, no network.

Run: python3 -m unittest test_darrencode_backup -v
"""

import hashlib
import io
import json
import os
import sqlite3
import subprocess
import sys
import tarfile
import tempfile
import time
import unittest

SCRIPT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "darrencode_backup.py")

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import darrencode_backup as backup  # noqa: E402


def write(path, content):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    mode = "wb" if isinstance(content, bytes) else "w"
    with open(path, mode) as handle:
        handle.write(content)


def read(path):
    with open(path, "rb") as handle:
        return handle.read()


def tree_snapshot(root):
    snapshot = {}
    for dirpath, _dirnames, filenames in os.walk(root):
        for name in filenames:
            path = os.path.join(dirpath, name)
            rel = os.path.relpath(path, root)
            snapshot[rel] = hashlib.sha256(read(path)).hexdigest()
    return snapshot


class BackupTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(prefix="darrencode-backup-test-")
        self.addCleanup(self.tmp.cleanup)
        self.home = os.path.join(self.tmp.name, "home")
        self.out_dir = os.path.join(self.tmp.name, "backups")
        os.makedirs(self.home)
        os.makedirs(self.out_dir)
        self.build_home(self.home)

    def build_home(self, home):
        write(
            os.path.join(home, ".darrencode/User/settings.json"),
            json.dumps(
                {
                    "editor.fontSize": 14,
                    "workbench.colorTheme": "Default Dark",
                    "github.apiKey": "sk-live-should-not-ship",
                    "nested": {"password": "hunter2", "keep": True},
                }
            ),
        )
        write(os.path.join(home, ".darrencode/User/keybindings.json"), "[]\n")
        write(
            os.path.join(home, ".darrencode/User/snippets/python.json"),
            '{"Print": {"prefix": "pr", "body": ["print($0)"]}}\n',
        )
        write(os.path.join(home, ".darrencode/extensions/publisher.alpha-1.0.0/package.json"), "{}\n")
        write(os.path.join(home, ".darrencode/extensions/publisher.beta-2.0.0/package.json"), "{}\n")
        write(os.path.join(home, ".styx/memory/notes.md"), "remember this\n")
        write(os.path.join(home, ".styx/memory_inbox.jsonl"), '{"note": "inbox"}\n')
        write(os.path.join(home, ".claude/CLAUDE.md"), "# Rules\n")
        write(
            os.path.join(home, ".claude/settings.json"),
            json.dumps({"model": "opus", "authToken": "tok-should-not-ship"}),
        )
        write(os.path.join(home, ".claude/skills/demo/SKILL.md"), "# Demo skill\n")
        write(os.path.join(home, ".claude/skills/demo/helper.py"), "print('not backed up')\n")
        write(
            os.path.join(home, ".hermes/config.yaml"),
            "model: hermes\napi_key: sk-hermes-should-not-ship\ntemperature: 0.5\n",
        )
        write(
            os.path.join(home, ".config/darrencode/backup-settings.json"),
            json.dumps({"destination": "both", "keep": 5}),
        )

    def run_cli(self, *argv, **kwargs):
        env = dict(os.environ)
        env.update(kwargs.get("env") or {})
        proc = subprocess.run(
            [sys.executable, SCRIPT] + list(argv),
            capture_output=True,
            text=True,
            env=env,
        )
        try:
            payload = json.loads(proc.stdout)
        except ValueError:
            self.fail(
                "stdout is not one JSON value: %r (stderr: %r)"
                % (proc.stdout, proc.stderr)
            )
        return proc.returncode, payload

    def create(self, home=None, out=None):
        code, payload = self.run_cli(
            "create",
            "--home", home or self.home,
            "--out", out or self.out_dir,
            "--app-version", "1.2.3",
        )
        self.assertEqual(code, 0, payload)
        self.assertTrue(payload["ok"], payload)
        return payload

    def manifest_of(self, archive):
        with tarfile.open(archive, "r:gz") as tar:
            return json.loads(tar.extractfile("manifest.json").read().decode("utf-8"))

    def members_of(self, archive):
        with tarfile.open(archive, "r:gz") as tar:
            return tar.getnames()

    def retar(self, archive, mutate):
        """Rewrite an archive after mutate(files dict of name to bytes)."""
        with tarfile.open(archive, "r:gz") as tar:
            files = {
                member.name: tar.extractfile(member).read()
                for member in tar.getmembers()
                if member.isfile()
            }
        mutate(files)
        with tarfile.open(archive, "w:gz") as tar:
            for name, data in sorted(files.items()):
                info = tarfile.TarInfo(name)
                info.size = len(data)
                tar.addfile(info, io.BytesIO(data))

    def test_create_inspect_roundtrip(self):
        created = self.create()
        archive = created["archive"]
        self.assertRegex(
            os.path.basename(archive),
            r"^darrencode-backup-\d{8}-\d{6}\.tar\.gz$",
        )
        self.assertGreater(created["files"], 0)
        self.assertGreater(created["bytes"], 0)

        code, summary = self.run_cli("inspect", "--archive", archive)
        self.assertEqual(code, 0, summary)
        self.assertTrue(summary["ok"])
        self.assertEqual(summary["schemaVersion"], 1)
        self.assertEqual(summary["appVersion"], "1.2.3")
        self.assertEqual(summary["createdAt"], created["createdAt"])
        self.assertEqual(summary["files"], created["files"])
        self.assertFalse(summary["newerSchema"])
        self.assertEqual(summary["extensions"], 2)
        self.assertEqual(
            summary["extensionNames"],
            ["publisher.alpha-1.0.0", "publisher.beta-2.0.0"],
        )
        for category in ("editor", "styx", "claude", "hermes", "backup"):
            self.assertIn(category, summary["categories"])

        manifest = self.manifest_of(archive)
        for entry in manifest["files"]:
            self.assertIn("sha256", entry)
            self.assertIn("size", entry)
            self.assertIn("category", entry)
        self.assertNotIn("hostname", json.dumps(manifest).lower())

        fresh = os.path.join(self.tmp.name, "fresh-home")
        code, restored = self.run_cli(
            "restore", "--archive", archive, "--home", fresh
        )
        self.assertEqual(code, 0, restored)
        self.assertTrue(restored["ok"])
        self.assertEqual(
            read(os.path.join(fresh, ".styx/memory/notes.md")), b"remember this\n"
        )
        self.assertEqual(
            read(os.path.join(fresh, ".claude/skills/demo/SKILL.md")),
            b"# Demo skill\n",
        )
        # Only SKILL.md files come along from the skills tree.
        self.assertFalse(
            os.path.exists(os.path.join(fresh, ".claude/skills/demo/helper.py"))
        )
        # Extension binaries are not backed up, only the names.
        self.assertFalse(os.path.exists(os.path.join(fresh, ".darrencode/extensions")))

    def test_secret_files_excluded(self):
        write(os.path.join(self.home, ".styx/memory/drive-credentials.json"), "{}\n")
        write(os.path.join(self.home, ".styx/memory/.env"), "KEY=value\n")
        write(os.path.join(self.home, ".darrencode/User/snippets/api-token.json"), "{}\n")
        write(os.path.join(self.home, ".styx/memory/server.pem"), "pem\n")
        write(os.path.join(self.home, ".styx/memory/id_rsa"), "key\n")
        write(os.path.join(self.home, ".styx/memory/my-secret-notes.md"), "shh\n")

        archive = self.create()["archive"]
        members = self.members_of(archive)
        for banned in (
            "drive-credentials.json",
            ".env",
            "api-token.json",
            "server.pem",
            "id_rsa",
            "my-secret-notes.md",
        ):
            self.assertFalse(
                any(member.endswith(banned) for member in members),
                "%s leaked into %s" % (banned, members),
            )
        skipped = {item["path"] for item in self.manifest_of(archive)["skipped"]}
        self.assertIn(".styx/memory/drive-credentials.json", skipped)
        self.assertIn(".darrencode/User/snippets/api-token.json", skipped)

    def test_settings_secret_keys_scrubbed(self):
        archive = self.create()["archive"]
        with tarfile.open(archive, "r:gz") as tar:
            settings = json.loads(
                tar.extractfile(".darrencode/User/settings.json").read().decode("utf-8")
            )
            claude = json.loads(
                tar.extractfile(".claude/settings.json").read().decode("utf-8")
            )
            hermes = tar.extractfile(".hermes/config.yaml").read().decode("utf-8")
            blob = b"".join(
                tar.extractfile(member).read()
                for member in tar.getmembers()
                if member.isfile()
            )
        self.assertEqual(settings["editor.fontSize"], 14)
        self.assertEqual(settings["nested"], {"keep": True})
        self.assertNotIn("github.apiKey", settings)
        self.assertEqual(claude, {"model": "opus"})
        self.assertIn("model: hermes", hermes)
        self.assertNotIn("api_key", hermes)
        for secret in (b"sk-live-should-not-ship", b"hunter2",
                       b"tok-should-not-ship", b"sk-hermes-should-not-ship"):
            self.assertNotIn(secret, blob)
        manifest = self.manifest_of(archive)
        # apiKey, nested password, authToken, hermes api_key.
        self.assertEqual(manifest["scrubbedSecretKeys"], 4)

    def test_checksum_corruption_detected(self):
        archive = self.create()["archive"]

        def tamper(files):
            data = bytearray(files[".styx/memory/notes.md"])
            data[0] ^= 0x01
            files[".styx/memory/notes.md"] = bytes(data)

        self.retar(archive, tamper)
        code, payload = self.run_cli("inspect", "--archive", archive)
        self.assertNotEqual(code, 0)
        self.assertFalse(payload["ok"])
        self.assertIn("sha256", payload["error"])

        fresh = os.path.join(self.tmp.name, "fresh-home")
        code, payload = self.run_cli(
            "restore", "--archive", archive, "--home", fresh
        )
        self.assertNotEqual(code, 0)
        self.assertFalse(payload["ok"])
        self.assertFalse(os.path.exists(os.path.join(fresh, ".styx")))

    def test_restore_dry_run_writes_nothing(self):
        archive = self.create()["archive"]
        settings = os.path.join(self.home, ".darrencode/User/settings.json")
        write(settings, json.dumps({"editor.fontSize": 20}))
        before = tree_snapshot(self.home)

        code, plan = self.run_cli(
            "restore", "--archive", archive, "--home", self.home, "--dry-run"
        )
        self.assertEqual(code, 0, plan)
        self.assertTrue(plan["ok"])
        self.assertIn(".darrencode/User/settings.json", plan["wouldWrite"])
        self.assertIn(".claude/CLAUDE.md", plan["wouldSkip"])
        self.assertEqual(tree_snapshot(self.home), before)
        self.assertFalse(
            os.path.exists(os.path.join(self.home, ".darrencode/backup-rollback"))
        )

    def test_restore_refuses_newer_local_without_force(self):
        archive = self.create()["archive"]
        settings = os.path.join(self.home, ".darrencode/User/settings.json")
        write(settings, json.dumps({"editor.fontSize": 20}))
        future = time.time() + 3600
        os.utime(settings, (future, future))

        code, payload = self.run_cli(
            "restore", "--archive", archive, "--home", self.home
        )
        self.assertNotEqual(code, 0)
        self.assertFalse(payload["ok"])
        self.assertIn("newer", payload["error"])
        self.assertEqual(json.loads(read(settings)), {"editor.fontSize": 20})

    def test_restore_with_force_keeps_rollback_copy(self):
        archive = self.create()["archive"]
        settings = os.path.join(self.home, ".darrencode/User/settings.json")
        write(settings, json.dumps({"editor.fontSize": 20}))
        future = time.time() + 3600
        os.utime(settings, (future, future))

        code, payload = self.run_cli(
            "restore", "--archive", archive, "--home", self.home, "--force"
        )
        self.assertEqual(code, 0, payload)
        self.assertTrue(payload["ok"])
        restored = json.loads(read(settings))
        self.assertEqual(restored["editor.fontSize"], 14)
        rollback = payload["rollback"]
        self.assertTrue(rollback)
        kept = os.path.join(rollback, ".darrencode/User/settings.json")
        self.assertEqual(json.loads(read(kept)), {"editor.fontSize": 20})

    def test_schema_too_new_refused(self):
        archive = self.create()["archive"]

        def bump(files):
            manifest = json.loads(files["manifest.json"].decode("utf-8"))
            manifest["schemaVersion"] = 2
            files["manifest.json"] = json.dumps(manifest).encode("utf-8")

        self.retar(archive, bump)
        code, summary = self.run_cli("inspect", "--archive", archive)
        self.assertEqual(code, 0, summary)
        self.assertTrue(summary["newerSchema"])

        fresh = os.path.join(self.tmp.name, "fresh-home")
        code, payload = self.run_cli(
            "restore", "--archive", archive, "--home", fresh
        )
        self.assertNotEqual(code, 0)
        self.assertFalse(payload["ok"])
        self.assertIn("schemaVersion", payload["error"])

        code, payload = self.run_cli(
            "restore", "--archive", archive, "--home", fresh, "--force-schema"
        )
        self.assertEqual(code, 0, payload)
        self.assertTrue(payload["ok"])

    def test_prune_keeps_n_and_list_orders_newest_first(self):
        names = []
        for index in range(4):
            name = "darrencode-backup-2026010%d-000000.tar.gz" % (index + 1)
            path = os.path.join(self.out_dir, name)
            write(path, b"not a real archive")
            stamp = time.time() - (4 - index) * 100
            os.utime(path, (stamp, stamp))
            names.append(name)
        write(os.path.join(self.out_dir, "unrelated.tar.gz"), b"keep me")

        code, listing = self.run_cli("list", "--dir", self.out_dir)
        self.assertEqual(code, 0, listing)
        self.assertEqual(
            [os.path.basename(item["archive"]) for item in listing],
            list(reversed(names)),
        )
        # Corrupt archives are listed with an error, not silently dropped.
        self.assertTrue(all(not item["ok"] and "error" in item for item in listing))

        code, payload = self.run_cli(
            "prune", "--dir", self.out_dir, "--keep", "2"
        )
        self.assertEqual(code, 0, payload)
        self.assertEqual(len(payload["kept"]), 2)
        self.assertEqual(len(payload["deleted"]), 2)
        remaining = sorted(os.listdir(self.out_dir))
        self.assertEqual(
            remaining, sorted(names[2:] + ["unrelated.tar.gz"])
        )

    def test_path_traversal_member_rejected(self):
        archive = os.path.join(self.out_dir, "darrencode-backup-20260101-000000.tar.gz")
        manifest = {
            "schemaVersion": 1,
            "appVersion": "1.0.0",
            "createdAt": "2026-01-01T00:00:00Z",
            "files": [],
            "skipped": [],
            "extensions": [],
        }
        with tarfile.open(archive, "w:gz") as tar:
            data = json.dumps(manifest).encode("utf-8")
            info = tarfile.TarInfo("manifest.json")
            info.size = len(data)
            tar.addfile(info, io.BytesIO(data))
            evil = b"pwned"
            info = tarfile.TarInfo("../evil.txt")
            info.size = len(evil)
            tar.addfile(info, io.BytesIO(evil))

        code, payload = self.run_cli("inspect", "--archive", archive)
        self.assertNotEqual(code, 0)
        self.assertFalse(payload["ok"])

        fresh = os.path.join(self.tmp.name, "fresh-home")
        code, payload = self.run_cli(
            "restore", "--archive", archive, "--home", fresh
        )
        self.assertNotEqual(code, 0)
        self.assertFalse(payload["ok"])
        self.assertFalse(os.path.exists(os.path.join(self.tmp.name, "evil.txt")))

    def test_sqlite_snapshot_and_wal_excluded(self):
        db_path = os.path.join(self.home, ".styx/memory/state.db")
        os.makedirs(os.path.dirname(db_path), exist_ok=True)
        conn = sqlite3.connect(db_path)
        conn.execute("PRAGMA journal_mode=WAL")
        conn.execute("CREATE TABLE notes (body TEXT)")
        conn.execute("INSERT INTO notes VALUES ('from the database')")
        conn.commit()
        conn.close()
        write(db_path + "-wal", b"stale sidecar")

        archive = self.create()["archive"]
        members = self.members_of(archive)
        self.assertIn(".styx/memory/state.db", members)
        self.assertNotIn(".styx/memory/state.db-wal", members)

        fresh = os.path.join(self.tmp.name, "fresh-home")
        code, payload = self.run_cli(
            "restore", "--archive", archive, "--home", fresh
        )
        self.assertEqual(code, 0, payload)
        conn = sqlite3.connect(os.path.join(fresh, ".styx/memory/state.db"))
        rows = conn.execute("SELECT body FROM notes").fetchall()
        conn.close()
        self.assertEqual(rows, [("from the database",)])



class AesGcmVectorTest(unittest.TestCase):
    """The pure-Python AES-256-GCM against published NIST vectors."""

    def test_zero_key_and_nonce(self):
        # NIST GCM test vectors, 256 bit key, 96 bit IV, no AAD.
        tag_only = backup.aes256_gcm_encrypt(bytes(32), bytes(12), b"", b"")
        self.assertEqual(
            tag_only.hex(), "530f8afbc74536b9a963b4f1c4cb738b"
        )
        sealed = backup.aes256_gcm_encrypt(bytes(32), bytes(12), bytes(16), b"")
        self.assertEqual(
            sealed.hex(),
            "cea7403d4d606b6e074ec5d3baf39d18"
            "d0d1c8a799996bf0265b98b5d48ab919",
        )
        self.assertEqual(
            backup.aes256_gcm_decrypt(bytes(32), bytes(12), sealed, b""),
            bytes(16),
        )

    def test_vector_with_aad_and_partial_block(self):
        # McGrew and Viega GCM test case with a 256 bit key, AAD, and a
        # plaintext that is not a whole number of blocks.
        key = bytes.fromhex(
            "feffe9928665731c6d6a8f9467308308feffe9928665731c6d6a8f9467308308"
        )
        nonce = bytes.fromhex("cafebabefacedbaddecaf888")
        plaintext = bytes.fromhex(
            "d9313225f88406e5a55909c5aff5269a86a7a9531534f7da2e4c303d8a318a72"
            "1c3c0c95956809532fcf0e2449a6b525b16aedf5aa0de657ba637b39"
        )
        aad = bytes.fromhex("feedfacedeadbeeffeedfacedeadbeefabaddad2")
        sealed = backup.aes256_gcm_encrypt(key, nonce, plaintext, aad)
        self.assertEqual(
            sealed.hex(),
            "522dc1f099567d07f47f37a32a84427d643a8cdcbfe5c0c97598a2bd2555d1aa"
            "8cb08e48590dbb3da7b08b1056828838c5f61e6393ba7a0abcc9f662"
            "76fc6ece0f4e1768cddf8853bb2d551b",
        )
        self.assertEqual(
            backup.aes256_gcm_decrypt(key, nonce, sealed, aad), plaintext
        )
        with self.assertRaises(backup.WrongPassphraseError):
            backup.aes256_gcm_decrypt(key, nonce, sealed, b"other aad")


class EncryptedBackupTest(unittest.TestCase):
    """Passphrase envelope over the CLI. The passphrase travels in an
    environment variable, never in argv. Fixture helpers are borrowed
    from BackupTest without inheriting its test methods."""

    setUp = BackupTest.setUp
    build_home = BackupTest.build_home
    run_cli = BackupTest.run_cli
    create = BackupTest.create
    manifest_of = BackupTest.manifest_of

    ENV = {"DCBK_TEST_PASSPHRASE": "correct horse battery staple"}

    def create_encrypted(self, out=None):
        code, payload = self.run_cli(
            "create",
            "--home", self.home,
            "--out", out or self.out_dir,
            "--app-version", "1.2.3",
            "--passphrase-env", "DCBK_TEST_PASSPHRASE",
            env=self.ENV,
        )
        self.assertEqual(code, 0, payload)
        self.assertTrue(payload["ok"], payload)
        self.assertTrue(payload["encrypted"], payload)
        return payload

    def test_encrypted_roundtrip_inspect_and_restore(self):
        created = self.create_encrypted()
        archive = created["archive"]
        self.assertRegex(
            os.path.basename(archive),
            r"^darrencode-backup-\d{8}-\d{6}\.tar\.gz\.enc$",
        )
        raw = read(archive)
        self.assertTrue(backup.is_encrypted_bytes(raw))
        magic, header_line, _ciphertext = raw.split(b"\n", 2)
        self.assertEqual(magic, b"DCBKENC1")
        header = json.loads(header_line.decode("utf-8"))
        self.assertEqual(header["version"], 1)
        self.assertEqual(header["kdf"], "PBKDF2-HMAC-SHA256")
        self.assertEqual(header["iterations"], 600000)
        self.assertEqual(header["cipher"], "AES-256-GCM")
        self.assertNotIn(b"remember this", raw)

        code, summary = self.run_cli(
            "inspect", "--archive", archive,
            "--passphrase-env", "DCBK_TEST_PASSPHRASE", env=self.ENV,
        )
        self.assertEqual(code, 0, summary)
        self.assertTrue(summary["ok"])
        self.assertTrue(summary["encrypted"])
        self.assertEqual(
            summary["encryption"],
            {"enabled": True, "cipher": "AES-256-GCM",
             "kdf": "PBKDF2-HMAC-SHA256"},
        )
        self.assertEqual(summary["files"], created["files"])

        fresh = os.path.join(self.tmp.name, "fresh-home")
        code, restored = self.run_cli(
            "restore", "--archive", archive, "--home", fresh,
            "--passphrase-env", "DCBK_TEST_PASSPHRASE", env=self.ENV,
        )
        self.assertEqual(code, 0, restored)
        self.assertEqual(
            read(os.path.join(fresh, ".styx/memory/notes.md")),
            b"remember this\n",
        )

    def test_inspect_without_passphrase_reports_encrypted(self):
        archive = self.create_encrypted()["archive"]
        code, payload = self.run_cli("inspect", "--archive", archive)
        self.assertNotEqual(code, 0)
        self.assertFalse(payload["ok"])
        self.assertTrue(payload["encrypted"])
        self.assertIn("encrypted", payload["error"])

        fresh = os.path.join(self.tmp.name, "fresh-home")
        code, payload = self.run_cli(
            "restore", "--archive", archive, "--home", fresh
        )
        self.assertNotEqual(code, 0)
        self.assertTrue(payload["encrypted"])
        self.assertFalse(os.path.exists(os.path.join(fresh, ".styx")))

    def test_wrong_passphrase_refused_cleanly(self):
        archive = self.create_encrypted()["archive"]
        code, payload = self.run_cli(
            "inspect", "--archive", archive,
            "--passphrase-env", "DCBK_TEST_PASSPHRASE",
            env={"DCBK_TEST_PASSPHRASE": "wrong passphrase"},
        )
        self.assertNotEqual(code, 0)
        self.assertFalse(payload["ok"])
        self.assertTrue(payload["encrypted"])
        self.assertEqual(
            payload["error"], "Wrong passphrase, or the backup is damaged"
        )

    def test_tampered_ciphertext_refused(self):
        archive = self.create_encrypted()["archive"]
        raw = bytearray(read(archive))
        raw[-1] ^= 0x01
        write(archive, bytes(raw))
        code, payload = self.run_cli(
            "inspect", "--archive", archive,
            "--passphrase-env", "DCBK_TEST_PASSPHRASE", env=self.ENV,
        )
        self.assertNotEqual(code, 0)
        self.assertEqual(
            payload["error"], "Wrong passphrase, or the backup is damaged"
        )

    def test_tampered_header_refused_through_aad(self):
        archive = self.create_encrypted()["archive"]
        raw = read(archive)
        tampered = raw.replace(
            b'"iterations":600000', b'"iterations":600001', 1
        )
        self.assertEqual(len(tampered), len(raw))
        write(archive, tampered)
        code, payload = self.run_cli(
            "inspect", "--archive", archive,
            "--passphrase-env", "DCBK_TEST_PASSPHRASE", env=self.ENV,
        )
        self.assertNotEqual(code, 0)
        self.assertEqual(
            payload["error"], "Wrong passphrase, or the backup is damaged"
        )

    def test_plain_archive_still_inspects_and_restores(self):
        created = self.create()
        self.assertFalse(created["encrypted"])
        archive = created["archive"]
        self.assertFalse(backup.is_encrypted_bytes(read(archive)))
        manifest = self.manifest_of(archive)
        self.assertEqual(manifest["encryption"], {"enabled": False})
        code, summary = self.run_cli("inspect", "--archive", archive)
        self.assertEqual(code, 0, summary)
        self.assertFalse(summary["encrypted"])
        fresh = os.path.join(self.tmp.name, "fresh-home")
        code, restored = self.run_cli(
            "restore", "--archive", archive, "--home", fresh
        )
        self.assertEqual(code, 0, restored)

    def test_secrets_stay_out_of_the_ciphertext(self):
        write(
            os.path.join(self.home, ".styx/memory/api-token.txt"),
            "sk-live-planted-secret\n",
        )
        archive = self.create_encrypted()["archive"]
        raw = read(archive)
        for secret in (
            b"sk-live-planted-secret",
            b"sk-live-should-not-ship",
            b"hunter2",
            b"tok-should-not-ship",
            b"sk-hermes-should-not-ship",
        ):
            self.assertNotIn(secret, raw)
        plain = backup.decrypt_archive_bytes(
            raw, self.ENV["DCBK_TEST_PASSPHRASE"]
        )
        for secret in (b"sk-live-planted-secret", b"sk-live-should-not-ship"):
            self.assertNotIn(secret, plain)

    def test_archive_names_both_forms_list_and_prune(self):
        self.assertTrue(
            backup.is_archive_name("darrencode-backup-20261213-093015.tar.gz")
        )
        self.assertTrue(
            backup.is_archive_name(
                "darrencode-backup-20261213-093015.tar.gz.enc"
            )
        )
        self.assertFalse(
            backup.is_archive_name("darrencode-backup-20261213-093015.enc")
        )
        self.assertFalse(backup.is_archive_name("notes.tar.gz.enc"))
        names = []
        for index, suffix in enumerate(
            (".tar.gz.enc", ".tar.gz.enc", ".tar.gz")
        ):
            name = "darrencode-backup-2026010%d-000000%s" % (index + 1, suffix)
            path = os.path.join(self.out_dir, name)
            write(path, b"not a real archive")
            stamp = time.time() - (3 - index) * 100
            os.utime(path, (stamp, stamp))
            names.append(name)
        code, listing = self.run_cli("list", "--dir", self.out_dir)
        self.assertEqual(code, 0, listing)
        self.assertEqual(
            [os.path.basename(item["archive"]) for item in listing],
            list(reversed(names)),
        )
        code, payload = self.run_cli(
            "prune", "--dir", self.out_dir, "--keep", "2"
        )
        self.assertEqual(code, 0, payload)
        self.assertEqual(len(payload["deleted"]), 1)
        self.assertTrue(payload["deleted"][0].endswith(names[0]))

    def test_encrypted_archive_lists_as_encrypted_error(self):
        archive = self.create_encrypted()["archive"]
        code, listing = self.run_cli("list", "--dir", self.out_dir)
        self.assertEqual(code, 0, listing)
        self.assertEqual(len(listing), 1)
        self.assertFalse(listing[0]["ok"])
        self.assertTrue(listing[0]["encrypted"])
        self.assertEqual(listing[0]["archive"], archive)

    def test_passphrase_env_must_be_set(self):
        code, payload = self.run_cli(
            "create", "--home", self.home, "--out", self.out_dir,
            "--passphrase-env", "DCBK_TEST_PASSPHRASE_UNSET",
        )
        self.assertNotEqual(code, 0)
        self.assertFalse(payload["ok"])
        self.assertIn("DCBK_TEST_PASSPHRASE_UNSET", payload["error"])
        self.assertEqual(os.listdir(self.out_dir), [])

    def test_explicit_out_name_gains_enc_suffix(self):
        target = os.path.join(self.out_dir, "my-backup.tar.gz")
        created = self.create_encrypted(out=target)
        self.assertEqual(created["archive"], target + ".enc")
        self.assertTrue(os.path.isfile(target + ".enc"))

if __name__ == "__main__":
    unittest.main()
