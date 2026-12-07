# SuperHive memory backup to Google Drive

Darren wants SuperHive memories and knowledge to survive a phone change: if
the app is deleted on one phone and installed on another, the project
continues from the same Hive state. This directory holds the export, restore,
and Drive upload path. No existing app file was touched to build it.

## Where the state lives

`android/app/src/main/assets/server.js`, in the `startBundledSuperHive`
section, creates `~/.superhive` in the phone Linux home and runs the
vendored SuperHive CLI (0.8.0, see `scripts/download-superhive.sh`) there.
The CLI keeps its SQLite database and state files in that directory. The
exact database filename is not named anywhere in this repo, because the
vendored bundle is not unpacked in this checkout, so the export backs up
the whole `~/.superhive` directory and snapshots every SQLite file it
finds, instead of guessing one filename.

## Design

Snapshot backup, not row-level sync. One export is one self-contained
`.tar.gz` with a `manifest.json`: file list with SHA-256, per-database
table and row counts, creation time, and device label. Restore replaces
local state with the backup, after checks. Last backup wins.

- A live SQLite database is never copied file by file. Each database is
  snapshotted with the SQLite backup API, which gives a consistent copy
  even while the Hive server is running. Export needs no server stop.
- Write-ahead log sidecars (`-wal`, `-shm`, `-journal`) are excluded from
  the archive. The backup API folds committed WAL data into the snapshot,
  and a stale WAL from another phone would only corrupt a restore.
- `launcher.log` is excluded. It is an append-only launcher log, not
  memory or knowledge.
- Restore refuses to run while the Hive server answers on its port, and
  refuses to overwrite newer local state unless `--force` is given. The
  previous state is kept beside the restored one as
  `~/.superhive.pre-restore-<timestamp>` until Darren deletes it after a
  clean start.
- Every archive is verified before restore: SHA-256 per file, SQLite
  `integrity_check` per database, row counts against the manifest.

## Files

- `superhive_backup.py`: export, verify, restore. Python 3 standard
  library only.
- `drive_auth.py`: the one-tap Google sign-in. Opens the Google sign-in
  page, catches the authorization code on a loopback address, exchanges
  it for tokens, and stores the refresh token at 0600. Python 3
  standard library only.
- `drive_oauth_client.json`: the OAuth client ID, filled once by the
  developer (see "One-time developer setup" below). Darren never edits
  this file.
- `drive_sync.py`: upload, list, download against the Google Drive API
  v3. Python 3 standard library only (urllib). Takes the credential
  written by `drive_auth.py signin`; it performs no sign-in itself.
- `test_superhive_backup.py`: round-trip test on a sample database.
  Run it with `python3 test_superhive_backup.py`.
- `test_drive_auth.py`: tests for the sign-in flow against a local stub
  server, no live Google call. Run it with `python3 test_drive_auth.py`.
- `README.md`: this file.

## Sign in once: Darren's only step

Run in the phone Linux layer (Termux shell):

```
python3 scripts/superhive-drive-sync/drive_auth.py signin
```

It prints a Google sign-in link and opens it in the browser. Darren taps
it, signs in with the Google account whose Drive should hold the backups,
and grants Drive access. Google sends the browser back to this phone, the
script catches the sign-in there, and the refresh token is stored at
`~/.config/darrencode/drive-credentials.json` (mode 0600). That is the
whole step. No Cloud Console, no Playground, no token to copy by hand.

Check the sign-in any time with:

```
python3 scripts/superhive-drive-sync/drive_auth.py status
python3 scripts/superhive-drive-sync/drive_auth.py status --live
```

The `--live` form also exchanges the stored token and confirms Drive
answers. If the token was revoked, sign in again with the same command.

## Back up from the old phone

Run in the phone Linux layer (Termux shell, where `~/.superhive` lives):

```
python3 scripts/superhive-drive-sync/superhive_backup.py export
python3 scripts/superhive-drive-sync/drive_sync.py upload --archive superhive-backup-<device>-<time>.tar.gz
```

The upload puts the archive in a Drive folder named `DarrenCode
SuperHive`, created by the script on first use. The archive name carries
the device label and UTC time, so backups from two phones never collide.

## Restore on the new phone

Install the app, run SuperHive once so `~/.superhive` exists, then stop
it. Then, in the phone Linux layer:

```
python3 scripts/superhive-drive-sync/drive_auth.py signin
python3 scripts/superhive-drive-sync/drive_sync.py download --out /tmp/superhive-restore.tar.gz
python3 scripts/superhive-drive-sync/superhive_backup.py verify --archive /tmp/superhive-restore.tar.gz
python3 scripts/superhive-drive-sync/superhive_backup.py restore --archive /tmp/superhive-restore.tar.gz
```

Start the app again. SuperHive loads the restored state. Delete the
`~/.superhive.pre-restore-<timestamp>` safety copy only after the Hive
starts cleanly and the rooms and memories are visible.

If the new phone already has newer memories than the backup, restore
refuses. That is deliberate. Re-run with `--force` only if losing the
newer local state is what you mean.

## Manual path, no API at all

If the Drive upload script is ever unusable, the same result is one
manual step: upload the exported `.tar.gz` in the Drive app or Drive web
into the `DarrenCode SuperHive` folder, download it on the new phone,
then run `verify` and `restore` above. The archive format is identical
either way.

## One-time developer setup (not Darren's step)

The sign-in works because the OAuth client is pre-configured in
`drive_oauth_client.json`. Darren never touches this file or this
section. A developer does it once, before the APK is built with the
client ID inside:

1. Open Google Cloud Console and sign in with the Darren Labs Google
   account. Create a project (any name, for example `DarrenCode
   SuperHive Backup`), then enable the Google Drive API for it (APIs
   and Services, Library, search "Google Drive API", Enable).
2. In APIs and Services, Credentials, create an OAuth client ID of type
   Desktop app. Give it any name, for example `DarrenCode SuperHive`.
   Google shows a client ID and a client secret.
3. Open `scripts/superhive-drive-sync/drive_oauth_client.json` and
   replace the placeholder value with the real client ID. The file
   holds exactly two fields: `client_id` (required) and
   `client_secret` (optional). Paste the secret too if one was shown;
   if the secret is left empty, the flow uses PKCE only, which Google
   accepts for a Desktop app client. Do not commit a real secret to a
   public repo; fill the secret at build time from a private source
   if the repo is public.
4. Rebuild the APK so the filled config ships with it, then confirm
   the placeholder is gone: `grep REPLACE-ME
   scripts/superhive-drive-sync/drive_oauth_client.json` must print
   nothing. If the placeholder is still there, `drive_auth.py signin`
   refuses with a clear message instead of sending Darren to a broken
   Google page.

Why a Desktop app client: Google allows any loopback redirect URI
(`http://127.0.0.1:<port>`) for that type, so no exact redirect URI has
to be registered, and the phone catches the sign-in on a local port
with no code to paste. No redirect URI, no Playground, no manual
token for anyone.

Scope note: `drive.file` is deliberately narrow. The app can only see
and manage files it created itself, never the rest of the Drive. The
backup folder is created by the script, so its files are inside that
scope. A one-off access token also works for a single run: save it to a
0600 file and pass `--token-file`, or set env
`SUPERHIVE_DRIVE_TOKEN`. Access tokens expire, typically after one hour.

Never paste a token, client secret, or refresh token into chat, a repo
file, or a screenshot. The scripts never print one, and they refuse to
read a credentials file that is group or world readable.

## Drive API calls used

All calls are Drive API v3, as documented by Google. Upload:
`POST https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart`
for archives up to 5 MB, and `uploadType=resumable` above that. Folder
create and file list: `POST` and `GET
https://www.googleapis.com/drive/v3/files`. Download: `GET
https://www.googleapis.com/drive/v3/files/{id}?alt=media`. Sign-in:
`GET https://accounts.google.com/o/oauth2/v2/auth` with PKCE, then
token exchange: `POST https://oauth2.googleapis.com/token` with
`grant_type=authorization_code` (first sign-in) or
`grant_type=refresh_token` (every later run).

## What is verified, and what is not

Verified in this sandbox (exit code 0): `test_superhive_backup.py`
(export, verify, delete-the-original, restore, and byte-for-byte row
comparison, including a row left in the write-ahead log, plus the two
restore guards); `test_drive_auth.py` (41 checks: PKCE challenge
matches S256 of the verifier, the sign-in URL carries the client ID,
loopback redirect, drive.file scope, offline access, consent, and
state, the code and refresh-token exchanges send the right bodies
against a stub server with and without a client secret, the
credentials file is written at 0600 with nothing printed, the
placeholder client ID is refused, the loopback callback returns the
code and rejects a state mismatch, and the CLI build-url, signin
refusal, and status paths behave).

Not verified: a live Google sign-in, which needs the developer client
ID filled in and Darren tapping the link on the phone, and a live
upload or download against Google Drive, plus a restore on a real
phone against the real SuperHive database filename, which this
checkout does not contain. The export handles any SQLite filename it
finds, so the unknown filename is covered by design, not by a guess.

## Hook into the app

The hook is applied in `android/app/src/main/assets/server.js`, in the
SuperHive launcher: when `SUPERHIVE_BACKUP_ON_START=1`, the server start
exports `~/.superhive` to a timestamped archive in
`~/.superhive-backups`, at most one export a day, so frequent editor
starts do not fill the disk. The hook only runs when this start actually
launched the server. It exports only; nothing uploads to Drive until
Darren runs `drive_sync.py upload` by hand, so no Hive state leaves the
phone on its own.
