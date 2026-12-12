#!/usr/bin/env python3
"""Create, inspect, restore, list, and prune DarrenCode backups.

This is the reference implementation of the DarrenCode backup archive
format. The native Android settings screens are the user surface; they will
either implement this same format in Kotlin or invoke this script in the
Linux layer. Either way the format stays identical, and this script plus its
tests are the oracle the native side is checked against. See
docs/BACKUP_RESTORE.md for the proposal.

One backup is one .tar.gz holding allowlisted files at their home-relative
paths plus a manifest.json at the archive root. The manifest records
schemaVersion, appVersion, createdAt (UTC, no hostname), and per file the
path, sha256, size, and category. It also records the installed extension
names (names only, never binaries), files that were skipped with reasons,
and how many secret-looking settings keys were scrubbed.

Safety rules, modelled on extensions/superhive/scripts/superhive_backup.py:
- Allowlist only. Nothing outside the named paths is ever collected, and a
  hard denylist (credential, token, secret, key, and env filenames) applies
  anywhere inside the allowlisted trees.
- Settings JSON is scrubbed: keys that look like a token, secret, password,
  or API key are dropped before archiving, at any nesting depth.
- SQLite files are snapshotted with the sqlite3 backup API, never copied
  file by file, and WAL sidecars (-wal, -shm, -journal) are excluded.
- Restore verifies checksums before touching the home, refuses a backup
  whose schema is newer than this script unless --force-schema is given,
  refuses to overwrite local files newer than the backup unless --force is
  given, stages beside the home, keeps a rollback copy of every file it
  overwrites, and puts the rollback copies back if applying fails midway.
- Archive members that are absolute, contain .., or are links are rejected,
  so a crafted archive cannot write outside the home. Restored paths must
  also be on the same allowlist the creator uses.

Every command prints one JSON object (list prints a JSON array) to stdout
and exits nonzero with {"ok": false, "error": ...} on failure.

Usage:
  python3 darrencode_backup.py create --home DIR --out FILE_OR_DIR
  python3 darrencode_backup.py inspect --archive FILE [--app-schema N]
  python3 darrencode_backup.py restore --archive FILE --home DIR [--dry-run]
  python3 darrencode_backup.py list --dir DIR
  python3 darrencode_backup.py prune --dir DIR --keep N

Standard library only. No network, no credentials, no third-party packages.
"""

import argparse
import fnmatch
import hashlib
import json
import os
import re
import shutil
import sqlite3
import sys
import tarfile
import tempfile
import urllib.request
from datetime import datetime, timezone

SCHEMA_VERSION = 1
MANIFEST_NAME = "manifest.json"
ARCHIVE_GLOB = "darrencode-backup-*.tar.gz"

DB_SUFFIXES = (".db", ".sqlite", ".sqlite3")
WAL_SUFFIXES = ("-wal", "-shm", "-journal")

# Hard denylist, matched case-insensitively against the filename anywhere in
# an allowlisted tree. drive-credentials.json is already covered by the
# credential pattern; it stays listed because it is the one file this
# project has actually produced and it must never ride along.
DENY_PATTERNS = (
    "*credential*",
    "*token*",
    "*secret*",
    "*.pem",
    "*.key",
    "id_rsa*",
    ".env*",
    "drive-credentials.json",
)

# Single files collected when present: (home-relative path, category).
SINGLE_FILES = (
    (".darrencode/data/Machine/settings.json", "editor"),
    (".darrencode/User/settings.json", "editor"),
    (".darrencode/User/keybindings.json", "editor"),
    (".styx/memory_inbox.jsonl", "styx"),
    (".claude/CLAUDE.md", "claude"),
    (".claude/settings.json", "claude"),
    (".hermes/config.yaml", "hermes"),
    (".config/darrencode/backup-settings.json", "backup"),
)

# Trees collected recursively: (home-relative dir, category, name filter).
# A name filter of None takes every file the denylist lets through.
TREES = (
    (".darrencode/User/snippets", "editor", None),
    (".styx/memory", "styx", None),
    (".claude/skills", "claude", "SKILL.md"),
)

EXTENSIONS_DIR = ".darrencode/extensions"

SECRET_KEY_MARKERS = ("token", "secret", "password", "passwd", "apikey")
SECRET_KEY_RE = re.compile(
    r'"[^"]*(?:token|secret|password|passwd|api[-_]?key)[^"]*"\s*:',
    re.IGNORECASE,
)


class BackupError(Exception):
    """A failure the caller should see as {"ok": false, "error": ...}."""


def utc_now():
    return datetime.now(timezone.utc)


def iso_utc(moment):
    return moment.strftime("%Y-%m-%dT%H:%M:%S.%fZ")


def parse_iso_utc(text):
    for fmt in ("%Y-%m-%dT%H:%M:%S.%fZ", "%Y-%m-%dT%H:%M:%SZ"):
        try:
            return datetime.strptime(text, fmt).replace(tzinfo=timezone.utc)
        except (TypeError, ValueError):
            continue
    raise BackupError("manifest createdAt is not a UTC timestamp: %r" % (text,))


def sha256_file(path):
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def sqlite_uri(path):
    """Read-only SQLite URI with ? # % and friends escaped.

    Same reasoning as superhive_backup.py: a bare file: URI breaks on a
    filename holding ? or #, opens a different empty database, and the
    snapshot comes back empty while every check still passes.
    """
    return "file:" + urllib.request.pathname2url(os.path.abspath(path)) + "?mode=ro"


def is_database_file(name):
    lower = name.lower()
    if lower.endswith(WAL_SUFFIXES):
        return False
    return lower.endswith(DB_SUFFIXES)


def snapshot_database(source_path, dest_path):
    """Consistent snapshot of one SQLite file via the backup API."""
    source = sqlite3.connect(sqlite_uri(source_path), uri=True)
    dest = sqlite3.connect(dest_path)
    try:
        source.backup(dest)
    finally:
        source.close()
    try:
        rows = dest.execute("PRAGMA integrity_check").fetchall()
        if [row[0] for row in rows] != ["ok"]:
            raise BackupError(
                "integrity_check failed for %s: %s" % (source_path, rows)
            )
    finally:
        dest.close()


def denied_name(name):
    lower = name.lower()
    return any(fnmatch.fnmatchcase(lower, pattern) for pattern in DENY_PATTERNS)


def secret_key(key):
    normalised = re.sub(r"[^a-z0-9]", "", str(key).lower())
    return any(marker in normalised for marker in SECRET_KEY_MARKERS)


def scrub_json_value(value):
    """Drop secret-looking keys at any depth. Returns (value, dropped)."""
    if isinstance(value, dict):
        dropped = 0
        kept = {}
        for key, item in value.items():
            if secret_key(key):
                dropped += 1
                continue
            kept_item, item_dropped = scrub_json_value(item)
            kept[key] = kept_item
            dropped += item_dropped
        return kept, dropped
    if isinstance(value, list):
        dropped = 0
        kept = []
        for item in value:
            kept_item, item_dropped = scrub_json_value(item)
            kept.append(kept_item)
            dropped += item_dropped
        return kept, dropped
    return value, 0


def scrub_settings_bytes(raw, rel):
    """Scrub one settings JSON file. Returns (bytes, dropped) or (None, why).

    Editor settings are often JSONC with comments. If the file does not
    parse as plain JSON it is copied verbatim only when no secret-looking
    key is visible in the text; otherwise it is skipped rather than risk
    archiving a secret the scrubber could not reach.
    """
    try:
        parsed = json.loads(raw.decode("utf-8"))
    except (UnicodeDecodeError, ValueError):
        if SECRET_KEY_RE.search(raw.decode("utf-8", "replace")):
            return None, "settings file is not plain JSON and names a secret-looking key"
        return raw, 0
    scrubbed, dropped = scrub_json_value(parsed)
    if dropped == 0:
        return raw, 0
    text = json.dumps(scrubbed, indent=2, ensure_ascii=False) + "\n"
    return text.encode("utf-8"), dropped


def scrub_hermes_config(raw):
    """Drop config.yaml lines whose key looks secret. Returns (bytes, dropped).

    Hermes config can carry provider API keys. The backup keeps the shape
    of the config and leaves the keys behind to be re-entered after a
    restore, the same bargain the settings scrub makes.
    """
    text = raw.decode("utf-8", "replace")
    kept = []
    dropped = 0
    for line in text.splitlines():
        match = re.match(r"^(\s*-?\s*)([A-Za-z0-9_.-]+)\s*:", line)
        if match and secret_key(match.group(2)):
            dropped += 1
            continue
        kept.append(line)
    if dropped == 0:
        return raw, 0
    return ("\n".join(kept) + "\n").encode("utf-8"), dropped


def category_for(rel):
    for path, category in SINGLE_FILES:
        if rel == path:
            return category
    for tree, category, _name_filter in TREES:
        if rel.startswith(tree + "/"):
            return category
    return None


def allowed_restore_path(rel):
    """True when a manifest path is one the creator would have collected."""
    if category_for(rel) is None:
        return False
    if denied_name(os.path.basename(rel)):
        return False
    if rel.startswith(".claude/skills/"):
        return os.path.basename(rel) == "SKILL.md"
    return True


def collect(home, out_path):
    """Walk the allowlist. Returns (entries, skipped, extensions).

    entries is a list of dicts with rel path, absolute source, category.
    skipped is a list of {"path", "reason"} for anything the allowlist
    reached but a safety rule kept out.
    """
    entries = []
    skipped = []
    out_real = os.path.realpath(out_path) if out_path else None

    def consider(rel, category):
        source = os.path.join(home, rel)
        name = os.path.basename(rel)
        if os.path.islink(source):
            skipped.append({"path": rel, "reason": "symlink, not followed"})
            return
        if denied_name(name):
            skipped.append({"path": rel, "reason": "denylisted filename"})
            return
        if name.lower().endswith(WAL_SUFFIXES):
            skipped.append({"path": rel, "reason": "SQLite WAL sidecar"})
            return
        if out_real and os.path.realpath(source) == out_real:
            skipped.append({"path": rel, "reason": "the archive being written"})
            return
        entries.append({"path": rel, "source": source, "category": category})

    for rel, category in SINGLE_FILES:
        if os.path.isfile(os.path.join(home, rel)) or os.path.islink(
            os.path.join(home, rel)
        ):
            consider(rel, category)

    for tree, category, name_filter in TREES:
        root = os.path.join(home, tree)
        if os.path.islink(root):
            skipped.append({"path": tree, "reason": "symlink, not followed"})
            continue
        if not os.path.isdir(root):
            continue
        for dirpath, dirnames, filenames in os.walk(root):
            dirnames.sort()
            for dirname in list(dirnames):
                if os.path.islink(os.path.join(dirpath, dirname)):
                    rel = os.path.relpath(os.path.join(dirpath, dirname), home)
                    skipped.append(
                        {"path": rel.replace(os.sep, "/"),
                         "reason": "symlink, not followed"}
                    )
                    dirnames.remove(dirname)
            for filename in sorted(filenames):
                rel = os.path.relpath(os.path.join(dirpath, filename), home)
                rel = rel.replace(os.sep, "/")
                if name_filter and filename != name_filter:
                    skipped.append(
                        {"path": rel, "reason": "only %s files are backed up" % name_filter}
                    )
                    continue
                consider(rel, category)

    extensions = []
    ext_root = os.path.join(home, EXTENSIONS_DIR)
    if os.path.isdir(ext_root) and not os.path.islink(ext_root):
        extensions = sorted(os.listdir(ext_root))

    entries.sort(key=lambda entry: entry["path"])
    skipped.sort(key=lambda item: item["path"])
    return entries, skipped, extensions


def stage_entry(entry, staged_root, scrubbed):
    """Copy one collected file into the staging tree, scrubbing as needed.

    Returns the manifest file record, or None when the file is skipped at
    this stage (the caller records the reason).
    """
    rel = entry["path"]
    dest = os.path.join(staged_root, rel)
    os.makedirs(os.path.dirname(dest), exist_ok=True)
    name = os.path.basename(rel)
    if is_database_file(name):
        snapshot_database(entry["source"], dest)
    elif name in ("settings.json", "backup-settings.json"):
        with open(entry["source"], "rb") as handle:
            raw = handle.read()
        cleaned, dropped_or_why = scrub_settings_bytes(raw, rel)
        if cleaned is None:
            return None, dropped_or_why
        if dropped_or_why:
            scrubbed.append({"path": rel, "count": dropped_or_why})
        with open(dest, "wb") as handle:
            handle.write(cleaned)
    elif rel == ".hermes/config.yaml":
        with open(entry["source"], "rb") as handle:
            raw = handle.read()
        cleaned, dropped = scrub_hermes_config(raw)
        if dropped:
            scrubbed.append({"path": rel, "count": dropped})
        with open(dest, "wb") as handle:
            handle.write(cleaned)
    else:
        shutil.copy2(entry["source"], dest)
    record = {
        "path": rel,
        "sha256": sha256_file(dest),
        "size": os.path.getsize(dest),
        "category": entry["category"],
    }
    return record, None


def cmd_create(args):
    home = os.path.abspath(args.home)
    if not os.path.isdir(home):
        raise BackupError("home directory not found: %s" % args.home)
    created = utc_now()
    out = args.out
    if os.path.isdir(out) or out.endswith(os.sep):
        stamp = created.strftime("%Y%m%d-%H%M%S")
        out = os.path.join(out, "darrencode-backup-%s.tar.gz" % stamp)
    out = os.path.abspath(out)
    os.makedirs(os.path.dirname(out) or ".", exist_ok=True)

    entries, skipped, extensions = collect(home, out)
    scrubbed = []
    records = []
    with tempfile.TemporaryDirectory(prefix="darrencode-backup-") as staged:
        for entry in entries:
            record, why = stage_entry(entry, staged, scrubbed)
            if record is None:
                skipped.append({"path": entry["path"], "reason": why})
            else:
                records.append(record)
        skipped.sort(key=lambda item: item["path"])
        manifest = {
            "schemaVersion": SCHEMA_VERSION,
            "appVersion": args.app_version,
            "createdAt": iso_utc(created),
            "files": records,
            "skipped": skipped,
            "extensions": extensions,
            "scrubbedSecretKeys": sum(item["count"] for item in scrubbed),
            "scrubbed": scrubbed,
            # Reserved for the optional passphrase encryption follow-up.
            # Archives are plain .tar.gz today; see docs/BACKUP_RESTORE.md.
            "encryption": {"enabled": False, "reserved": "passphrase"},
        }
        with open(os.path.join(staged, MANIFEST_NAME), "w", encoding="utf-8") as handle:
            json.dump(manifest, handle, indent=2, sort_keys=True)
            handle.write("\n")
        # Write beside the destination and rename, so a crash mid-write
        # never leaves a half archive where a good one is expected.
        fd, tmp_out = tempfile.mkstemp(
            prefix=".darrencode-backup-", suffix=".tmp",
            dir=os.path.dirname(out) or ".",
        )
        os.close(fd)
        try:
            with tarfile.open(tmp_out, "w:gz") as archive:
                archive.add(os.path.join(staged, MANIFEST_NAME), arcname=MANIFEST_NAME)
                for record in records:
                    archive.add(
                        os.path.join(staged, record["path"]), arcname=record["path"]
                    )
            os.replace(tmp_out, out)
        except BaseException:
            if os.path.exists(tmp_out):
                os.unlink(tmp_out)
            raise
    return {
        "ok": True,
        "archive": out,
        "bytes": os.path.getsize(out),
        "files": len(records),
        "createdAt": manifest["createdAt"],
        "extensions": len(extensions),
        "scrubbedSecretKeys": manifest["scrubbedSecretKeys"],
        "skipped": len(skipped),
    }


def safe_members(archive):
    """Validate every member before anything is extracted.

    Rejects absolute paths, .. components, links, and special files, so a
    crafted archive cannot write outside the staging directory. Returns the
    list of regular-file members.
    """
    members = []
    seen = set()
    for member in archive.getmembers():
        name = member.name
        if name.startswith("./"):
            name = name[2:]
        if member.isdir():
            continue
        if not member.isfile():
            raise BackupError("archive member is not a regular file: %s" % member.name)
        parts = name.replace("\\", "/").split("/")
        if os.path.isabs(name) or ".." in parts or "" in parts:
            raise BackupError("archive member escapes the archive: %s" % member.name)
        if name in seen:
            raise BackupError("archive holds a duplicate member: %s" % name)
        seen.add(name)
        member.name = name
        members.append(member)
    return members


def read_and_verify(archive_path, staged):
    """Extract into staged, then verify manifest and checksums there.

    Returns the manifest. Raises BackupError on any corruption. A schema
    newer than this script still verifies here; inspect reports it and
    restore is the command that refuses it.
    """
    if not os.path.isfile(archive_path):
        raise BackupError("archive not found: %s" % archive_path)
    try:
        with tarfile.open(archive_path, "r:gz") as archive:
            members = safe_members(archive)
            archive.extractall(staged, members=members, filter="data")
    except BackupError:
        raise
    except Exception as exc:
        raise BackupError("cannot read archive: %s" % exc)
    manifest_path = os.path.join(staged, MANIFEST_NAME)
    if not os.path.isfile(manifest_path):
        raise BackupError("archive has no manifest.json")
    try:
        with open(manifest_path, encoding="utf-8") as handle:
            manifest = json.load(handle)
    except ValueError as exc:
        raise BackupError("manifest.json is not valid JSON: %s" % exc)
    if not isinstance(manifest, dict):
        raise BackupError("manifest.json is not an object")
    schema = manifest.get("schemaVersion")
    if not isinstance(schema, int) or schema < 1:
        raise BackupError("manifest schemaVersion is missing or invalid: %r" % (schema,))
    parse_iso_utc(manifest.get("createdAt"))
    files = manifest.get("files")
    if not isinstance(files, list):
        raise BackupError("manifest files is missing or invalid")
    listed = set()
    for entry in files:
        if not isinstance(entry, dict):
            raise BackupError("manifest file entry is not an object")
        rel = entry.get("path")
        if not isinstance(rel, str) or not rel:
            raise BackupError("manifest file entry has no path")
        parts = rel.replace("\\", "/").split("/")
        if os.path.isabs(rel) or ".." in parts or "" in parts:
            raise BackupError("manifest path escapes the archive: %s" % rel)
        if rel in listed:
            raise BackupError("manifest lists a file twice: %s" % rel)
        listed.add(rel)
        path = os.path.join(staged, rel)
        if not os.path.isfile(path):
            raise BackupError("archived file missing: %s" % rel)
        if os.path.getsize(path) != entry.get("size"):
            raise BackupError("size mismatch for %s" % rel)
        if sha256_file(path) != entry.get("sha256"):
            raise BackupError("sha256 mismatch for %s" % rel)
    if schema <= SCHEMA_VERSION:
        # Schema 1 archives hold exactly the manifest plus the listed
        # files. Anything extra is tampering or a writer bug. A newer
        # schema may add members this script does not know, so the strict
        # check stops at the schemas this script understands.
        on_disk = set()
        for dirpath, _dirnames, filenames in os.walk(staged):
            for filename in filenames:
                rel = os.path.relpath(os.path.join(dirpath, filename), staged)
                on_disk.add(rel.replace(os.sep, "/"))
        extra = sorted(on_disk - listed - {MANIFEST_NAME})
        if extra:
            raise BackupError("archive holds files the manifest does not list: %s" % extra)
    return manifest


def inspect_summary(archive_path, manifest, app_schema):
    categories = {}
    for entry in manifest["files"]:
        category = entry.get("category", "unknown")
        categories[category] = categories.get(category, 0) + 1
    extensions = manifest.get("extensions") or []
    return {
        "ok": True,
        "archive": os.path.abspath(archive_path),
        "schemaVersion": manifest["schemaVersion"],
        "appVersion": manifest.get("appVersion"),
        "createdAt": manifest["createdAt"],
        "files": len(manifest["files"]),
        "bytes": os.path.getsize(archive_path),
        "totalFileBytes": sum(entry.get("size", 0) for entry in manifest["files"]),
        "categories": categories,
        "extensions": len(extensions),
        "extensionNames": extensions,
        "scrubbedSecretKeys": manifest.get("scrubbedSecretKeys", 0),
        "encryption": manifest.get("encryption", {"enabled": False}),
        "newerSchema": manifest["schemaVersion"] > app_schema,
    }


def cmd_inspect(args):
    with tempfile.TemporaryDirectory(prefix="darrencode-inspect-") as staged:
        manifest = read_and_verify(args.archive, staged)
    return inspect_summary(args.archive, manifest, args.app_schema)


def cmd_restore(args):
    home = os.path.abspath(args.home)
    parent = os.path.dirname(home) or "."
    os.makedirs(parent, exist_ok=True)
    # Stage beside the home so applying is a same-filesystem rename and a
    # failure before the apply leaves the home untouched.
    staged = tempfile.mkdtemp(prefix=".darrencode-restore-", dir=parent)
    try:
        manifest = read_and_verify(args.archive, staged)
        schema = manifest["schemaVersion"]
        if schema > SCHEMA_VERSION and not args.force_schema:
            raise BackupError(
                "backup schemaVersion %d is newer than supported %d; "
                "update the app, or pass --force-schema to restore anyway"
                % (schema, SCHEMA_VERSION)
            )
        for entry in manifest["files"]:
            if not allowed_restore_path(entry["path"]):
                raise BackupError(
                    "manifest path is not on the backup allowlist: %s" % entry["path"]
                )
        # A crafted or foreign archive must not plant secret keys either:
        # scrub staged settings the same way create does.
        scrubbed = 0
        for entry in manifest["files"]:
            rel = entry["path"]
            name = os.path.basename(rel)
            staged_path = os.path.join(staged, rel)
            if name in ("settings.json", "backup-settings.json"):
                with open(staged_path, "rb") as handle:
                    cleaned, dropped = scrub_settings_bytes(handle.read(), rel)
                if cleaned is None:
                    raise BackupError("refusing to restore %s: %s" % (rel, dropped))
                if dropped:
                    scrubbed += dropped
                    with open(staged_path, "wb") as handle:
                        handle.write(cleaned)
            elif rel == ".hermes/config.yaml":
                with open(staged_path, "rb") as handle:
                    cleaned, dropped = scrub_hermes_config(handle.read())
                if dropped:
                    scrubbed += dropped
                    with open(staged_path, "wb") as handle:
                        handle.write(cleaned)

        backup_time = parse_iso_utc(manifest["createdAt"]).timestamp()
        would_write = []
        would_skip = []
        conflicts = []
        for entry in manifest["files"]:
            rel = entry["path"]
            dest = os.path.join(home, rel)
            if os.path.isfile(dest) and not os.path.islink(dest):
                if sha256_file(dest) == sha256_file(os.path.join(staged, rel)):
                    would_skip.append(rel)
                    continue
                if os.path.getmtime(dest) > backup_time:
                    conflicts.append(rel)
            would_write.append(rel)

        if args.dry_run:
            return {
                "ok": True,
                "dryRun": True,
                "archive": os.path.abspath(args.archive),
                "home": home,
                "schemaVersion": schema,
                "createdAt": manifest["createdAt"],
                "wouldWrite": would_write,
                "wouldSkip": would_skip,
                "newerLocal": conflicts,
                "wouldRefuse": bool(conflicts and not args.force),
                "extensions": manifest.get("extensions") or [],
            }
        if conflicts and not args.force:
            raise BackupError(
                "local files are newer than this backup (%s): %s; "
                "pass --force to overwrite them"
                % (manifest["createdAt"], ", ".join(conflicts))
            )

        stamp = utc_now().strftime("%Y%m%d-%H%M%S-%f")
        rollback_root = os.path.join(
            home, ".darrencode", "backup-rollback", stamp
        )
        overwritten = [
            rel for rel in would_write if os.path.lexists(os.path.join(home, rel))
        ]
        if overwritten:
            for rel in overwritten:
                source = os.path.join(home, rel)
                keep = os.path.join(rollback_root, rel)
                os.makedirs(os.path.dirname(keep), exist_ok=True)
                if os.path.islink(source) or not os.path.isfile(source):
                    # Keep the link itself, not whatever it points at.
                    if os.path.islink(source):
                        os.symlink(os.readlink(source), keep)
                    else:
                        raise BackupError(
                            "refusing to overwrite a non-file path: %s" % rel
                        )
                else:
                    shutil.copy2(source, keep)

        applied = []
        try:
            for rel in would_write:
                dest = os.path.join(home, rel)
                os.makedirs(os.path.dirname(dest), exist_ok=True)
                if os.path.islink(dest) or (os.path.lexists(dest) and not os.path.isfile(dest)):
                    os.unlink(dest)
                os.replace(os.path.join(staged, rel), dest)
                applied.append(rel)
        except BaseException:
            # Put back every file already applied: rollback copy where one
            # exists, removal where the restore created the file.
            for rel in applied:
                dest = os.path.join(home, rel)
                keep = os.path.join(rollback_root, rel)
                try:
                    if os.path.lexists(dest):
                        os.unlink(dest)
                    if os.path.lexists(keep):
                        os.makedirs(os.path.dirname(dest), exist_ok=True)
                        if os.path.islink(keep):
                            os.symlink(os.readlink(keep), dest)
                        else:
                            shutil.copy2(keep, dest)
                except OSError:
                    pass
            raise
        return {
            "ok": True,
            "dryRun": False,
            "archive": os.path.abspath(args.archive),
            "home": home,
            "schemaVersion": schema,
            "createdAt": manifest["createdAt"],
            "restored": would_write,
            "skipped": would_skip,
            "rollback": rollback_root if overwritten else None,
            "scrubbedSecretKeys": scrubbed,
            "extensions": manifest.get("extensions") or [],
        }
    finally:
        shutil.rmtree(staged, ignore_errors=True)


def backup_files(directory):
    """Backup archives in a directory, newest first by mtime then name."""
    if not os.path.isdir(directory):
        raise BackupError("directory not found: %s" % directory)
    found = []
    for name in os.listdir(directory):
        path = os.path.join(directory, name)
        if fnmatch.fnmatchcase(name, ARCHIVE_GLOB) and os.path.isfile(path):
            found.append(path)
    found.sort(key=lambda p: (os.path.getmtime(p), os.path.basename(p)), reverse=True)
    return found


def cmd_list(args):
    results = []
    for path in backup_files(args.dir):
        try:
            with tempfile.TemporaryDirectory(prefix="darrencode-inspect-") as staged:
                manifest = read_and_verify(path, staged)
            results.append(inspect_summary(path, manifest, SCHEMA_VERSION))
        except BackupError as exc:
            results.append(
                {"ok": False, "archive": os.path.abspath(path), "error": str(exc)}
            )
    return results


def cmd_prune(args):
    if args.keep < 0:
        raise BackupError("--keep must be zero or more")
    found = backup_files(args.dir)
    kept = found[: args.keep]
    deleted = []
    for path in found[args.keep :]:
        if os.path.islink(path):
            continue
        os.unlink(path)
        deleted.append(os.path.abspath(path))
    return {
        "ok": True,
        "dir": os.path.abspath(args.dir),
        "keep": args.keep,
        "kept": [os.path.abspath(path) for path in kept],
        "deleted": deleted,
    }


class JsonArgumentParser(argparse.ArgumentParser):
    def error(self, message):
        print(json.dumps({"ok": False, "error": message}))
        raise SystemExit(2)


def build_parser():
    parser = JsonArgumentParser(
        description="Create, inspect, restore, list, and prune DarrenCode backups."
    )
    sub = parser.add_subparsers(dest="command", required=True)

    p_create = sub.add_parser("create", help="back up a home directory")
    p_create.add_argument("--home", required=True)
    p_create.add_argument("--out", required=True, help="archive file, or a directory")
    p_create.add_argument("--app-version", default="unknown")
    p_create.set_defaults(func=cmd_create)

    p_inspect = sub.add_parser("inspect", help="verify an archive and summarise it")
    p_inspect.add_argument("--archive", required=True)
    p_inspect.add_argument("--app-schema", type=int, default=SCHEMA_VERSION)
    p_inspect.set_defaults(func=cmd_inspect)

    p_restore = sub.add_parser("restore", help="restore an archive into a home")
    p_restore.add_argument("--archive", required=True)
    p_restore.add_argument("--home", required=True)
    p_restore.add_argument("--force", action="store_true",
                           help="allow overwriting newer local files")
    p_restore.add_argument("--force-schema", action="store_true",
                           help="allow a backup schema newer than supported")
    p_restore.add_argument("--dry-run", action="store_true",
                           help="print the plan and write nothing")
    p_restore.set_defaults(func=cmd_restore)

    p_list = sub.add_parser("list", help="list backups in a directory, newest first")
    p_list.add_argument("--dir", required=True)
    p_list.set_defaults(func=cmd_list)

    p_prune = sub.add_parser("prune", help="delete older backups beyond --keep")
    p_prune.add_argument("--dir", required=True)
    p_prune.add_argument("--keep", type=int, required=True)
    p_prune.set_defaults(func=cmd_prune)

    return parser


def main(argv=None):
    args = build_parser().parse_args(argv)
    try:
        result = args.func(args)
    except BackupError as exc:
        print(json.dumps({"ok": False, "error": str(exc)}))
        return 1
    except OSError as exc:
        print(json.dumps({"ok": False, "error": str(exc)}))
        return 1
    print(json.dumps(result))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
