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
- `drive_sync.py`: upload, list, download against the Google Drive API
  v3. Python 3 standard library only (urllib). Takes an
  already-authorized credential; it performs no sign-in itself.
- `test_superhive_backup.py`: round-trip test on a sample database.
  Run it with `python3 test_superhive_backup.py`.
- `README.md`: this file.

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

## The step Darren must do himself: Google sign-in

The upload script cannot sign in to Google on its own, and no credential
is stored in this repo. Darren does this once, in his own browser:

1. Open Google Cloud Console and sign in with the Google account whose
   Drive should hold the backups. Create a project (any name, for
   example `DarrenCode SuperHive Backup`), then enable the Google Drive
   API for it.
2. In APIs and Services, Credentials, create an OAuth client ID of type
   Web application. Add this exact authorized redirect URI, with no
   trailing slash: `https://developers.google.com/oauthplayground`
3. Open the Google OAuth 2.0 Playground at
   `https://developers.google.com/oauthplayground`, open its settings
   (gear icon), tick "Use your own OAuth credentials", and paste the
   client ID and client secret from step 2.
4. In the Playground's "Input your own scopes" box, enter exactly:
   `https://www.googleapis.com/auth/drive.file`
   Then Authorize APIs, sign in with the same Google account, and consent.
5. Click "Exchange authorization code for tokens". Copy the
   `refresh_token` from the response.
6. Save a file at `~/.config/darrencode/drive-credentials.json` with
   mode 0600, holding only these three values:
   `{"client_id": "...", "client_secret": "...", "refresh_token": "..."}`
   Then run: `chmod 600 ~/.config/darrencode/drive-credentials.json`
   The upload script exchanges the refresh token for a fresh access
   token on every run, so no further sign-in is needed while the refresh
   token stays valid. If Google ever reports the refresh token invalid,
   repeat steps 3 to 5.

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
https://www.googleapis.com/drive/v3/files/{id}?alt=media`. Token
exchange: `POST https://www.googleapis.com/oauth2/v4/token` with
`grant_type=refresh_token`.

## What is verified, and what is not

Verified in this sandbox (see `test_superhive_backup.py`, exit code 0):
export, verify, delete-the-original, restore, and byte-for-byte row
comparison, including a row left in the write-ahead log, plus the two
restore guards (server listening, newer local state). Not verified: a
live upload or download against Google Drive, which needs Darren's
OAuth from the step above, and a restore on a real phone against the
real SuperHive database filename, which this checkout does not contain.
The export handles any SQLite filename it finds, so the unknown filename
is covered by design, not by a guess.

## Hook into the app (not applied)

No hook was added to any existing file. If the coordinator wants backup
to happen without a manual run, the snippet for it is in the delivery
report for this work, for the coordinator to apply. Until then, backup
is a manual command, which is the safe default: nothing uploads Darren's
Hive state anywhere until he runs it.
