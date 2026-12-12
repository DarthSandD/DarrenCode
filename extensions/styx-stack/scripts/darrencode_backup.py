#!/usr/bin/env python3
"""Create, inspect, restore, list, and prune DarrenCode backups.

This is the reference implementation of the DarrenCode backup archive
format. The native Android settings screens are the user surface; they will
either implement this same format in Kotlin or invoke this script in the
Linux layer. Either way the format stays identical, and this script plus its
tests are the oracle the native side is checked against. See
docs/BACKUP_RESTORE.md for the proposal.

One backup is one .tar.gz holding allowlisted files at their home-relative
paths plus a manifest.json at the archive root. With a passphrase, that
.tar.gz is wrapped whole in the DCBKENC1 envelope (AES-256-GCM keyed by
PBKDF2-HMAC-SHA256) and the file name gains a .enc suffix; the manifest
inside then records encryption as enabled. Plain archives from before
encryption existed still inspect and restore. The manifest records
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
      [--passphrase-env VAR]
  python3 darrencode_backup.py inspect --archive FILE [--app-schema N]
      [--passphrase-env VAR]
  python3 darrencode_backup.py restore --archive FILE --home DIR [--dry-run]
      [--passphrase-env VAR]

With --passphrase-env VAR the archive is wrapped in the DCBKENC1
passphrase envelope (AES-256-GCM, PBKDF2-HMAC-SHA256) and the file name
gains a .enc suffix. The passphrase itself is read from the named
environment variable, never from argv, so it stays out of process lists
and shell history. Inspect and restore of an encrypted archive need the
same option; without it they fail with {"ok": false, "encrypted": true}.
  python3 darrencode_backup.py list --dir DIR
  python3 darrencode_backup.py prune --dir DIR --keep N

Standard library only. No network, no credentials, no third-party packages.
"""

import argparse
import base64
import fnmatch
import hashlib
import hmac
import io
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
ARCHIVE_PREFIX = "darrencode-backup-"
ARCHIVE_SUFFIX = ".tar.gz"
ENCRYPTED_SUFFIX = ".tar.gz.enc"
ARCHIVE_GLOB = "darrencode-backup-*.tar.gz"

# Passphrase envelope, version 1. The envelope wraps the whole .tar.gz:
# a magic line, one JSON header line, then AES-256-GCM ciphertext with
# the 16 byte tag appended. The magic and header line exactly as written
# are the GCM additional authenticated data, so editing any header field
# (salt, nonce, iterations) fails authentication just like editing the
# ciphertext. The manifest schema stays 1: the envelope is an outer
# layer, older builds see a .enc name they cannot read, and new builds
# still read plain archives.
#
# The KDF is PBKDF2-HMAC-SHA256 at the OWASP recommended 600,000
# iterations. Argon2id would be the first choice on a desktop, but it
# has no platform API on Android and no Python standard library
# implementation, while PBKDF2-HMAC-SHA256 exists identically in the
# Android JCE and in hashlib. That keeps the Kotlin and Python formats
# byte compatible, which matters more here than the KDF ranking.
ENVELOPE_MAGIC = b"DCBKENC1\n"
ENVELOPE_VERSION = 1
KDF_NAME = "PBKDF2-HMAC-SHA256"
CIPHER_NAME = "AES-256-GCM"
KDF_ITERATIONS = 600000
# Bounds accepted on read. The floor stops a header edited down to a
# trivial work factor (the AAD would catch it anyway); the ceiling
# stops a crafted header from making inspect burn minutes of CPU
# before authentication can fail.
KDF_MIN_ITERATIONS = 100000
KDF_MAX_ITERATIONS = 2000000
SALT_BYTES = 16
NONCE_BYTES = 12
KEY_BYTES = 32
TAG_BYTES = 16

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

    encrypted = False


class PassphraseRequiredError(BackupError):
    """The archive is encrypted and no passphrase was supplied."""

    encrypted = True

    def __init__(self):
        super().__init__(
            "this backup is encrypted; pass --passphrase-env VAR naming "
            "the environment variable that holds its passphrase"
        )


class WrongPassphraseError(BackupError):
    """Authentication failed: wrong passphrase, or damaged bytes."""

    encrypted = True

    def __init__(self):
        super().__init__("Wrong passphrase, or the backup is damaged")


def is_archive_name(name):
    """True for plain and encrypted backup names; both sort by stamp."""
    return name.startswith(ARCHIVE_PREFIX) and name.endswith(
        (ARCHIVE_SUFFIX, ENCRYPTED_SUFFIX)
    )


def is_encrypted_bytes(data):
    return data.startswith(ENVELOPE_MAGIC)



# -- AES-256-GCM, pure Python -------------------------------------------------
#
# The standard library has no AES, and this script is standard library
# only, so the cipher lives here. Only the encrypt direction of the AES
# block function is needed: GCM is counter mode plus GHASH, and decrypt
# runs the same keystream. Correctness is pinned by NIST GCM test
# vectors in test_darrencode_backup.py and by cross-checking archives
# against the Kotlin/JCE implementation. T-tables keep it usable on
# megabyte archives; it is still far slower than a native cipher, which
# is acceptable for a reference script and a backup-sized payload.


def _gf256_mul(a, b):
    result = 0
    for _ in range(8):
        if b & 1:
            result ^= a
        a = ((a << 1) ^ 0x1B) & 0xFF if a & 0x80 else a << 1
        b >>= 1
    return result


def _build_aes_tables():
    # S-box from the GF(2^8) inverse plus the AES affine transform, so
    # no 256-entry table is transcribed by hand.
    sbox = []
    for value in range(256):
        inverse = 0
        if value:
            inverse = 1
            base = value
            exponent = 254
            while exponent:
                if exponent & 1:
                    inverse = _gf256_mul(inverse, base)
                base = _gf256_mul(base, base)
                exponent >>= 1
        s = inverse
        for shift in (1, 2, 3, 4):
            s ^= ((inverse << shift) | (inverse >> (8 - shift))) & 0xFF
        sbox.append((s ^ 0x63) & 0xFF)

    def word(b0, b1, b2, b3):
        return (b0 << 24) | (b1 << 16) | (b2 << 8) | b3

    # One table per input row: the MixColumns coefficients that row
    # contributes to an output column, applied to the S-box output.
    tables = ([], [], [], [])
    for value in range(256):
        s = sbox[value]
        s2 = _gf256_mul(s, 2)
        s3 = s2 ^ s
        tables[0].append(word(s2, s, s, s3))
        tables[1].append(word(s3, s2, s, s))
        tables[2].append(word(s, s3, s2, s))
        tables[3].append(word(s, s, s3, s2))
    return sbox, tables


_AES_SBOX, _AES_TABLES = _build_aes_tables()
_AES_RCON = (0x01, 0x02, 0x04, 0x08, 0x10, 0x20, 0x40)


def _aes256_round_keys(key):
    """Expand a 32 byte key into 15 rounds of 4 column words."""
    words = [
        int.from_bytes(key[i:i + 4], "big") for i in range(0, 32, 4)
    ]
    sbox = _AES_SBOX
    for i in range(8, 60):
        temp = words[i - 1]
        if i % 8 == 0:
            # RotWord, SubWord, then the round constant in the top byte.
            temp = (
                (sbox[(temp >> 16) & 0xFF] << 24)
                | (sbox[(temp >> 8) & 0xFF] << 16)
                | (sbox[temp & 0xFF] << 8)
                | sbox[(temp >> 24) & 0xFF]
            ) ^ (_AES_RCON[i // 8 - 1] << 24)
        elif i % 8 == 4:
            temp = (
                (sbox[(temp >> 24) & 0xFF] << 24)
                | (sbox[(temp >> 16) & 0xFF] << 16)
                | (sbox[(temp >> 8) & 0xFF] << 8)
                | sbox[temp & 0xFF]
            )
        words.append(words[i - 8] ^ temp)
    return [words[i:i + 4] for i in range(0, 60, 4)]


def _aes256_encrypt_block(round_keys, block):
    t0, t1, t2, t3 = _AES_TABLES
    state = [
        int.from_bytes(block[i:i + 4], "big") ^ round_keys[0][i // 4]
        for i in range(0, 16, 4)
    ]
    for round_index in range(1, 14):
        keys = round_keys[round_index]
        state = [
            t0[(state[c] >> 24) & 0xFF]
            ^ t1[(state[(c + 1) % 4] >> 16) & 0xFF]
            ^ t2[(state[(c + 2) % 4] >> 8) & 0xFF]
            ^ t3[state[(c + 3) % 4] & 0xFF]
            ^ keys[c]
            for c in range(4)
        ]
    sbox = _AES_SBOX
    keys = round_keys[14]
    out = bytearray()
    for c in range(4):
        word = (
            (sbox[(state[c] >> 24) & 0xFF] << 24)
            | (sbox[(state[(c + 1) % 4] >> 16) & 0xFF] << 16)
            | (sbox[(state[(c + 2) % 4] >> 8) & 0xFF] << 8)
            | sbox[state[(c + 3) % 4] & 0xFF]
        ) ^ keys[c]
        out += word.to_bytes(4, "big")
    return bytes(out)


_GHASH_R = 0xE1000000000000000000000000000000


def _gf128_mul(x, y):
    """Multiply in GHASH's field, bit-reflected, the slow clear way."""
    result = 0
    v = y
    for i in range(128):
        if (x >> (127 - i)) & 1:
            result ^= v
        v = (v >> 1) ^ _GHASH_R if v & 1 else v >> 1
    return result


class _GHash:
    """GHASH with a byte table over the hash subkey, built per key."""

    def __init__(self, subkey):
        h = int.from_bytes(subkey, "big")
        # tables[pos][byte] is the field product of that byte, sitting
        # at that position in a block, with h. Multiplication is
        # linear over GF(2), so a block product is the xor of its
        # sixteen byte products.
        self.tables = []
        for pos in range(16):
            basis = [
                _gf128_mul(1 << (127 - (pos * 8 + bit)), h)
                for bit in range(8)
            ]
            table = [0] * 256
            for value in range(1, 256):
                low = value & -value
                bit = 7 - (low.bit_length() - 1)
                table[value] = table[value ^ low] ^ basis[bit]
            self.tables.append(table)

    def _mul(self, x):
        result = 0
        for pos in range(16):
            result ^= self.tables[pos][(x >> (120 - 8 * pos)) & 0xFF]
        return result

    def digest(self, aad, ciphertext):
        y = 0
        for data in (aad, ciphertext):
            for offset in range(0, len(data), 16):
                block = data[offset:offset + 16]
                block = block + b"\x00" * (16 - len(block))
                y = self._mul(y ^ int.from_bytes(block, "big"))
        lengths = (len(aad) * 8).to_bytes(8, "big") + (
            len(ciphertext) * 8
        ).to_bytes(8, "big")
        y = self._mul(y ^ int.from_bytes(lengths, "big"))
        return y.to_bytes(16, "big")


def _gcm_crypt(round_keys, nonce, data):
    """Counter-mode keystream xor; encrypt and decrypt are the same."""
    if not data:
        return b""
    prefix = nonce
    counter = 2  # J0 is nonce || 1; the first data block uses inc32(J0).
    keystream = bytearray()
    while len(keystream) < len(data):
        keystream += _aes256_encrypt_block(
            round_keys, prefix + counter.to_bytes(4, "big")
        )
        counter = (counter + 1) & 0xFFFFFFFF
    mixed = int.from_bytes(data, "big") ^ int.from_bytes(
        keystream[:len(data)], "big"
    )
    return mixed.to_bytes(len(data), "big")


def aes256_gcm_encrypt(key, nonce, plaintext, aad):
    """Returns ciphertext with the 16 byte tag appended, as JCE does."""
    round_keys = _aes256_round_keys(key)
    ciphertext = _gcm_crypt(round_keys, nonce, plaintext)
    subkey = _aes256_encrypt_block(round_keys, b"\x00" * 16)
    s = _GHash(subkey).digest(aad, ciphertext)
    tag_mask = _aes256_encrypt_block(round_keys, nonce + b"\x00\x00\x00\x01")
    tag = bytes(a ^ b for a, b in zip(s, tag_mask))
    return ciphertext + tag


def aes256_gcm_decrypt(key, nonce, ciphertext_and_tag, aad):
    """Verifies the tag before returning any plaintext."""
    if len(ciphertext_and_tag) < TAG_BYTES:
        raise WrongPassphraseError()
    ciphertext = ciphertext_and_tag[:-TAG_BYTES]
    tag = ciphertext_and_tag[-TAG_BYTES:]
    round_keys = _aes256_round_keys(key)
    subkey = _aes256_encrypt_block(round_keys, b"\x00" * 16)
    s = _GHash(subkey).digest(aad, ciphertext)
    tag_mask = _aes256_encrypt_block(round_keys, nonce + b"\x00\x00\x00\x01")
    expected = bytes(a ^ b for a, b in zip(s, tag_mask))
    if not hmac.compare_digest(expected, tag):
        raise WrongPassphraseError()
    return _gcm_crypt(round_keys, nonce, ciphertext)


# -- Passphrase envelope ------------------------------------------------------


def _derive_key(passphrase, salt, iterations):
    """PBKDF2-HMAC-SHA256 over the UTF-8 passphrase, 32 byte key.

    Returns a bytearray so the caller can wipe it after use. The
    passphrase string itself is immutable in Python and cannot be
    wiped; it is never logged or written anywhere.
    """
    return bytearray(
        hashlib.pbkdf2_hmac(
            "sha256", passphrase.encode("utf-8"), salt, iterations, KEY_BYTES
        )
    )


def _wipe(buffer):
    for i in range(len(buffer)):
        buffer[i] = 0


def encrypt_archive_bytes(plain, passphrase):
    """Wrap .tar.gz bytes in the DCBKENC1 envelope."""
    if not passphrase:
        raise BackupError("a passphrase is required to encrypt a backup")
    salt = os.urandom(SALT_BYTES)
    nonce = os.urandom(NONCE_BYTES)
    header = {
        "version": ENVELOPE_VERSION,
        "kdf": KDF_NAME,
        "iterations": KDF_ITERATIONS,
        "salt": base64.b64encode(salt).decode("ascii"),
        "nonce": base64.b64encode(nonce).decode("ascii"),
        "cipher": CIPHER_NAME,
    }
    aad = ENVELOPE_MAGIC + json.dumps(
        header, separators=(",", ":")
    ).encode("utf-8") + b"\n"
    key = _derive_key(passphrase, salt, KDF_ITERATIONS)
    try:
        ciphertext = aes256_gcm_encrypt(bytes(key), nonce, plain, aad)
    finally:
        _wipe(key)
    return aad + ciphertext


def decrypt_archive_bytes(data, passphrase):
    """Unwrap a DCBKENC1 envelope back to .tar.gz bytes."""
    if not is_encrypted_bytes(data):
        raise BackupError("this file is not an encrypted DarrenCode backup")
    if not passphrase:
        raise PassphraseRequiredError()
    header_end = data.find(b"\n", len(ENVELOPE_MAGIC))
    if header_end < 0:
        raise WrongPassphraseError()
    aad = data[:header_end + 1]
    try:
        header = json.loads(
            data[len(ENVELOPE_MAGIC):header_end].decode("utf-8")
        )
        salt = base64.b64decode(header["salt"], validate=True)
        nonce = base64.b64decode(header["nonce"], validate=True)
        iterations = header["iterations"]
        valid = (
            header["version"] == ENVELOPE_VERSION
            and header["kdf"] == KDF_NAME
            and header["cipher"] == CIPHER_NAME
            and isinstance(iterations, int)
            and KDF_MIN_ITERATIONS <= iterations <= KDF_MAX_ITERATIONS
            and len(salt) == SALT_BYTES
            and len(nonce) == NONCE_BYTES
        )
    except (ValueError, KeyError, TypeError):
        raise WrongPassphraseError()
    if not valid:
        raise WrongPassphraseError()
    key = _derive_key(passphrase, salt, iterations)
    try:
        return aes256_gcm_decrypt(
            bytes(key), nonce, data[header_end + 1:], aad
        )
    finally:
        _wipe(key)


def passphrase_from_env(args):
    """The passphrase named by --passphrase-env, or None.

    The value comes from the environment, never argv. Naming a
    variable that is unset or empty is an error, not a silent plain
    archive or a silent skip of decryption.
    """
    name = getattr(args, "passphrase_env", None)
    if not name:
        return None
    value = os.environ.get(name)
    if not value:
        raise BackupError(
            "environment variable %s is unset or empty; it must hold "
            "the backup passphrase" % name
        )
    return value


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
    passphrase = passphrase_from_env(args)
    created = utc_now()
    out = args.out
    if os.path.isdir(out) or out.endswith(os.sep):
        stamp = created.strftime("%Y%m%d-%H%M%S")
        suffix = ENCRYPTED_SUFFIX if passphrase else ARCHIVE_SUFFIX
        out = os.path.join(out, "%s%s%s" % (ARCHIVE_PREFIX, stamp, suffix))
    elif passphrase and not out.endswith(".enc"):
        # The name must say the archive is encrypted, even when the
        # caller picked the file name.
        out = out + ".enc"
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
            # Inside the envelope when encrypted, so it is only
            # readable with the passphrase, like everything else.
            "encryption": (
                {"enabled": True, "cipher": CIPHER_NAME, "kdf": KDF_NAME}
                if passphrase
                else {"enabled": False}
            ),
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
            if passphrase:
                with open(tmp_out, "rb") as handle:
                    plain = handle.read()
                with open(tmp_out, "wb") as handle:
                    handle.write(encrypt_archive_bytes(plain, passphrase))
            os.replace(tmp_out, out)
        except BaseException:
            if os.path.exists(tmp_out):
                os.unlink(tmp_out)
            raise
    return {
        "ok": True,
        "archive": out,
        "encrypted": bool(passphrase),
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


def read_and_verify(archive_path, staged, passphrase=None):
    """Extract into staged, then verify manifest and checksums there.

    Returns the manifest. Raises BackupError on any corruption. A schema
    newer than this script still verifies here; inspect reports it and
    restore is the command that refuses it.
    """
    if not os.path.isfile(archive_path):
        raise BackupError("archive not found: %s" % archive_path)
    with open(archive_path, "rb") as handle:
        head = handle.read(len(ENVELOPE_MAGIC))
    encrypted = is_encrypted_bytes(head)
    if encrypted and not passphrase:
        raise PassphraseRequiredError()
    try:
        if encrypted:
            with open(archive_path, "rb") as handle:
                plain = decrypt_archive_bytes(handle.read(), passphrase)
            source = io.BytesIO(plain)
            archive = tarfile.open(fileobj=source, mode="r:gz")
        else:
            archive = tarfile.open(archive_path, "r:gz")
        with archive:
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
        "encrypted": bool(
            (manifest.get("encryption") or {}).get("enabled")
        ),
        "newerSchema": manifest["schemaVersion"] > app_schema,
    }


def cmd_inspect(args):
    passphrase = passphrase_from_env(args)
    with tempfile.TemporaryDirectory(prefix="darrencode-inspect-") as staged:
        manifest = read_and_verify(args.archive, staged, passphrase)
    return inspect_summary(args.archive, manifest, args.app_schema)


def cmd_restore(args):
    home = os.path.abspath(args.home)
    parent = os.path.dirname(home) or "."
    os.makedirs(parent, exist_ok=True)
    # Stage beside the home so applying is a same-filesystem rename and a
    # failure before the apply leaves the home untouched.
    passphrase = passphrase_from_env(args)
    staged = tempfile.mkdtemp(prefix=".darrencode-restore-", dir=parent)
    try:
        manifest = read_and_verify(args.archive, staged, passphrase)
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
        if is_archive_name(name) and os.path.isfile(path):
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
                {
                    "ok": False,
                    "archive": os.path.abspath(path),
                    "encrypted": bool(getattr(exc, "encrypted", False)),
                    "error": str(exc),
                }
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
    p_create.add_argument(
        "--passphrase-env", metavar="VAR",
        help="encrypt with the passphrase held in environment variable VAR",
    )
    p_create.set_defaults(func=cmd_create)

    p_inspect = sub.add_parser("inspect", help="verify an archive and summarise it")
    p_inspect.add_argument("--archive", required=True)
    p_inspect.add_argument("--app-schema", type=int, default=SCHEMA_VERSION)
    p_inspect.add_argument(
        "--passphrase-env", metavar="VAR",
        help="passphrase for an encrypted archive, from environment variable VAR",
    )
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
    p_restore.add_argument(
        "--passphrase-env", metavar="VAR",
        help="passphrase for an encrypted archive, from environment variable VAR",
    )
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
        payload = {"ok": False, "error": str(exc)}
        if getattr(exc, "encrypted", False):
            payload["encrypted"] = True
        print(json.dumps(payload))
        return 1
    except OSError as exc:
        print(json.dumps({"ok": False, "error": str(exc)}))
        return 1
    print(json.dumps(result))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
