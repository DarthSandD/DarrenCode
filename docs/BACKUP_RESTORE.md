# DarrenCode backup and restore

Proposal, plus the archive core that already exists. Plain version: DarrenCode
should be able to save the state that makes it feel like your editor, keep that
save somewhere an uninstall cannot delete, and offer it back on first launch
after a reinstall, an update, or a downgrade. It never restores silently.

## Where it lives in the app

Backup lives in the DarrenCode Android app's native settings, in the app's own
design. It has its own entry in the gear/manage menu, directly after
Background Survival, and stays reachable from the command palette. The screen
is minimalist, like Background Survival: one card with the last-backup status
(when, where, how big, whether it succeeded), a Back up now button, and
Restore links. Destination, schedule, retention, folder, Drive sign-in and
passphrase encryption sit behind an Advanced toggle. The first-launch restore
offer is a native screen too.

Boundary, stated plainly: Ferryman is the Styx harness design language only.
Ferryman tokens, fonts, and copy are not applied to native app screens, and
the Styx panels are untouched by this work. The Python core sits under
`extensions/styx-stack/scripts/` as packaging convenience, not as a user
surface. Nothing in the panels changes.

## What is backed up

Only an allowlist, relative to the Linux home:

- Editor state: `.darrencode/User/settings.json`,
  `.darrencode/User/keybindings.json`, and `.darrencode/User/snippets/`.
- Installed extensions: the names in `.darrencode/extensions/`, recorded in
  the manifest. Names only, never the extension binaries. A restore can use
  the list to reinstall them (follow-up, see below).
- Styx state: `.styx/memory/` and `.styx/memory_inbox.jsonl`. Styx panel
  choices and the workspace list are written by the native layer into
  `.config/darrencode/backup-settings.json` before each backup, and that file
  is backed up, so both ride along. That writer is follow-up work; the core
  already backs the file up when it exists.
- Claude config: `.claude/CLAUDE.md`, `.claude/settings.json`, and the
  `SKILL.md` files under `.claude/skills/` (the skill text, not whole skill
  folders or their scripts).
- Hermes config where safe: `.hermes/config.yaml`, with secret-looking lines
  removed (below).
- Backup settings themselves: `.config/darrencode/backup-settings.json`
  (destination, schedule, retention, workspace list, panel choices). A saved
  folder grant inside it is only a hint after a reinstall; Android does not
  keep the grant across an uninstall, so the user picks the folder again.

StyxRoom state in `~/.styxroom` is not in this archive. It already has its own
backup (`extensions/superhive/scripts/superhive_backup.py`) and its own Drive
folder, and both stay as they are.

## What is never backed up

- Secrets, tokens, passwords, API keys, signing keys, and
  `drive-credentials.json`.
- Any file whose name matches the hard denylist, anywhere in the allowlisted
  trees: `*credential*`, `*token*`, `*secret*`, `*.pem`, `*.key`, `id_rsa*`,
  `.env*`. Denylisted files are listed in the manifest as skipped, with the
  reason, so the omission is visible rather than silent.
- Secret-looking keys inside settings: in `settings.json` and
  `backup-settings.json`, any key naming a token, secret, password, or API
  key is dropped at any nesting depth before archiving, and the count is
  recorded in the manifest. The same scrub removes secret-looking lines from
  the Hermes config. After a restore, those values are re-entered by hand.
  That is the bargain: the backup is safe to keep in the cloud, and signing
  back in is part of restoring.
- SQLite write-ahead sidecars (`-wal`, `-shm`, `-journal`). Database files
  are snapshotted through the SQLite backup API, which folds committed data
  into a consistent copy, so a backup can run while things are live.

## Format

One backup is one versioned `.tar.gz`, named
`darrencode-backup-YYYYMMDD-HHMMSS.tar.gz`. Inside, files sit at their
home-relative paths, with `manifest.json` at the archive root. The manifest
holds:

- `schemaVersion` (1 today), `appVersion`, and `createdAt` in UTC. No
  hostname or device name.
- `files`: one entry per file with `path`, `sha256`, `size`, and `category`
  (editor, styx, claude, hermes, backup).
- `extensions`: the installed extension names.
- `skipped`: paths kept out, each with a reason.
- `scrubbedSecretKeys`: how many secret-looking keys or lines were removed.
- `encryption`: `{"enabled": false}` for a plain archive. Inside an
  encrypted archive it records the cipher and KDF (see Encryption).

The archive is written to a temporary name and renamed into place, so a crash
mid-write never leaves a half archive where a good one is expected.

## Where backups go

The user chooses local, cloud, or both.

Local means a folder the user picks. It must live outside app-private storage
or an uninstall deletes it with the app. The intended path is a device folder
picked through Android's Storage Access Framework (SAF), mirrored into the
Linux home so the backup core reads and writes a plain path, with the native
layer copying archives between the mirror and the picked folder. The fallback
is app-external storage, and it is weaker: say so in the UI, because it does
not guarantee survival across an uninstall the way a picked folder does.

Cloud means Google Drive, into a separate folder named
`DarrenCode Backups`. The existing `DarrenCode SuperHive` folder is
untouched; the two backups never share a folder or overwrite each other.
Sign-in is native, in the Backup settings screen: the same OAuth client
the bundled StyxRoom scripts use, the installed-app loopback flow with
PKCE, scope `drive.file` only. The refresh token is stored at
`~/.config/darrencode/drive-credentials.json` mode 0600, the same file
`drive_sync.py` reads, so signing in once serves both. Sign-out deletes
that file and asks Google to revoke the token. The screen shows the
signed-in account masked, for example `k***@gmail.com`.

## Schedule and retention

Three choices in native settings: manual only (Backup now), on change,
or daily. Daily and on-change run in the background through WorkManager,
with the app closed and across a reboot. On-change checks every
15 minutes and backs up only when a watched settings file changed since
the last backup; a debounced one-time check can also be enqueued.
Cloud destinations require a network connection; Android may delay
background work while the phone is idle, and the screen copy says so.
Check-on-launch remains as a fallback. A background failure is recorded
and shown on the Backup screen in plain words. Retention keeps the last
N archives per destination and prunes older ones after a successful
backup. One honest limit: with passphrase encryption on, scheduled
backups cannot run, because the passphrase is never stored. The worker
records that problem instead of writing a plain archive.

## Restore

On first launch after an install, update, or downgrade, the native layer
checks the chosen destinations for a backup. If one exists, it offers it with
a plain summary: when it was made, by which app version, how many files in
each category, and how many extensions were installed. The user can restore,
skip, or be reminded later. Nothing is overwritten without that choice, ever.

Before anything is written:

- Integrity check: every file is verified against its manifest sha256 and
  size. A corrupt archive is refused with the reason.
- Downgrade guard: if the backup's `schemaVersion` is newer than the app
  understands, restore is refused and the user is told to update the app. The
  core has a `--force-schema` escape hatch for development; the native UI
  should not offer it as a normal path.
- Dry-run listing: the restore plan is computed first and shown as what will
  change. Local files newer than the backup are named as conflicts; restore
  refuses to overwrite them unless the user explicitly confirms.
- Path safety: archive members that are absolute, contain `..`, or are links
  are rejected, and every restored path must be on the same allowlist the
  creator uses. A crafted archive cannot plant files outside the home or
  drop a credentials file into it.

The restore itself is atomic in effect: the archive is staged in a temporary
directory beside the home and verified there, the current version of every
file about to be overwritten is copied to
`~/.darrencode/backup-rollback/<timestamp>/`, and only then are files moved
into place. If applying fails midway, the rollback copies are put back. The
rollback copy stays until the user deletes it, so a restore they regret can
be undone by hand.

## Encryption

Optional passphrase encryption wraps the whole `.tar.gz` in an envelope,
and the file name gains a `.enc` suffix:
`darrencode-backup-YYYYMMDD-HHMMSS.tar.gz.enc`. Plain and encrypted names
sort together chronologically, and listing and pruning treat both as
backups. Secrets are excluded and scrubbed before encryption exactly as
for a plain archive; encryption protects the memory notes and settings
that do travel, which is the point for a cloud copy.

The envelope is versioned separately from the manifest. Bytes:

- The magic line `DCBKENC1\n`.
- One JSON header line, then a newline:
  `{"version":1,"kdf":"PBKDF2-HMAC-SHA256","iterations":600000,"salt":"<base64, 16 random bytes>","nonce":"<base64, 12 random bytes>","cipher":"AES-256-GCM"}`.
- AES-256-GCM ciphertext over the `.tar.gz` bytes, with the 16 byte tag
  appended, as the JCE produces it.

The magic and header line exactly as written are the GCM additional
authenticated data, so editing any header field (salt, nonce, iterations)
fails authentication just like editing the ciphertext. A wrong passphrase
and a damaged file are the same event to AES-GCM and share one message:
"Wrong passphrase, or the backup is damaged". An encrypted archive opened
without a passphrase is a distinct case, so the UI can ask for one instead
of reporting damage.

The key is PBKDF2-HMAC-SHA256 over the UTF-8 passphrase at 600,000
iterations, the OWASP recommendation. Argon2id would be the first choice
on a desktop, but it has no platform API on Android and no Python standard
library implementation, while PBKDF2-HMAC-SHA256 exists identically in the
JCE and in `hashlib`. Byte-compatible Kotlin and Python formats matter
more here than the KDF ranking. On read, iterations outside 100,000 to
2,000,000 are refused, so a crafted header cannot make inspect burn
minutes of CPU before authentication fails.

The manifest schema stays 1. The envelope version is the format bump: an
older build sees a `.enc` name it cannot read, and a new build still
inspects and restores plain archives from before encryption existed. The
manifest inside an encrypted archive records
`"encryption": {"enabled": true, "cipher": "AES-256-GCM", "kdf": "PBKDF2-HMAC-SHA256"}`;
a plain archive records `{"enabled": false}`. That field sits inside the
envelope, so it is only readable with the passphrase.

The passphrase is never stored, logged, or written into the archive. The
Python reference takes it from an environment variable named by
`--passphrase-env VAR` on `create`, `inspect`, and `restore`, never from
argv, so it stays out of process lists and shell history. Inspect or
restore of an encrypted archive without it fails with
`{"ok": false, "encrypted": true, ...}` and a nonzero exit.

A lost passphrase means an unreadable backup. There is no recovery path,
and the UI must say that before the first encrypted backup, not after.

## Implemented now, and what is follow-up

Implemented:

- Native Backup settings screen (destination, schedule, keep-last-N,
  folder pick, Drive sign-in and sign-out with masked account,
  encryption switch, Back up now, restore from folder or Drive, last
  backup and last problem in plain words), first-launch restore offer,
  SAF local folder that survives uninstall, Drive upload and download
  into `DarrenCode Backups`.
- WorkManager background scheduling for daily and on-change, surviving
  reboot, with check-on-launch as fallback.
- Passphrase encryption (see Encryption), identical in Kotlin and
  Python, plain archives from before encryption still restore.
- `extensions/styx-stack/scripts/darrencode_backup.py`, standard library
  only, the reference implementation of the format. Commands: `create`,
  `inspect`, `restore` (with `--dry-run`, `--force`, `--force-schema`),
  `list`, `prune`, and `--passphrase-env VAR` for encrypted archives.
- The Kotlin core in `backup/BackupArchive.kt`, cross-checked against
  the Python core both ways, encrypted and plain.

Follow-up, not implemented:

- The native writer that records the workspace list and Styx panel choices
  into `backup-settings.json` before each backup.
- Extension reinstall from the manifest list after a restore. It can fail
  offline or when a recorded version is gone; the restore summary should
  report which extensions came back and which did not.

## Native Kotlin or the Python script

Recommendation: the native side implements this same format in Kotlin, and
the Python core stays as the reference implementation and test oracle. The
reasons are practical. Restore has to work on first launch after a reinstall,
when the Linux layer may not be set up yet, and the offer screen needs to
read a manifest before any of that exists. The SAF picker, Drive sign-in, and
the scheduler are native anyway, so the archive code belongs with them. The
cost is a small tar reader and writer in Kotlin (gzip is built in; the format
uses regular files only, and the reader must accept ustar and pax extended
headers, which is what Python's tarfile emits).

Whichever side writes an archive, the format is identical: same naming, same
manifest fields, same allowlist and denylist, same scrub, same checks. Before
the native writer ships, it must pass a cross-check against this core: an
archive written by Kotlin inspects and restores cleanly through the Python
script, and the other way round, using shared test fixtures.
