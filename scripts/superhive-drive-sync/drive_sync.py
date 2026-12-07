#!/usr/bin/env python3
"""Move SuperHive backup archives between this machine and Google Drive.

Drive API v3, as documented by Google:
- Create a metadata-only file (used for the folder):
  POST https://www.googleapis.com/drive/v3/files
  with {"name": ..., "mimeType": "application/vnd.google-apps.folder"}.
- Upload with metadata (small files, 5 MB or less):
  POST https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart
  with a multipart/related body: JSON metadata first, file bytes second.
- Upload in resumable form (larger files):
  POST https://www.googleapis.com/upload/drive/v3/files?uploadType=resumable
  with JSON metadata, then PUT the bytes to the session URI from the
  Location response header, with a Content-Range header.
- List and search: GET https://www.googleapis.com/drive/v3/files?q=...
  with fields=files(id,name,size,createdTime).
- Download: GET https://www.googleapis.com/drive/v3/files/{id}?alt=media.
- Every request carries: Authorization: Bearer <access token>.

Authentication is a one-time Google sign-in, done by the script
drive_auth.py next to this one. Darren runs:

  python3 drive_auth.py signin

taps the Google sign-in link, signs in, and grants Drive access.
drive_auth.py stores the refresh token in the credentials file
(~/.config/darrencode/drive-credentials.json, mode 0600). This
script then exchanges that stored refresh token for a fresh access
token at the Google token endpoint before each run, so repeated
backups work without another sign-in. Keep that file at 0600
outside this repo; this script refuses to read one that is group
or world readable. The OAuth client ID itself is pre-configured by
the developer in drive_oauth_client.json (see README.md, one-time
developer setup); Darren never edits it.

A plain access token also works for a single run, from env
SUPERHIVE_DRIVE_TOKEN or a --token-file. Access tokens expire,
typically after one hour, so this form suits a single manual run
done right after getting the token.

The script never prints a token, a client secret, or a refresh token.
On a 401 it reports only that the token was rejected and the run must be
re-authorized. No credential is ever written into this repo.

Scope used throughout: https://www.googleapis.com/auth/drive.file
That scope is deliberately narrow: the app can only see and manage files it
created itself, never the rest of the Drive. The backup folder is created by
this script, so its files are inside that scope.

Usage:
  python3 drive_sync.py upload --archive superhive-backup-....tar.gz
  python3 drive_sync.py list
  python3 drive_sync.py download --name superhive-backup-....tar.gz --out /tmp/restore.tar.gz
  python3 drive_sync.py download-latest --out /tmp/restore.tar.gz

Standard library only (urllib). No Google client library install needed.
"""

import argparse
import json
import os
import stat
import sys
import urllib.error
import urllib.parse
import urllib.request

DRIVE_API = "https://www.googleapis.com/drive/v3"
UPLOAD_API = "https://www.googleapis.com/upload/drive/v3"
TOKEN_URL = "https://oauth2.googleapis.com/token"
FOLDER_NAME = "DarrenCode SuperHive"
FOLDER_MIME = "application/vnd.google-apps.folder"
SCOPE = "https://www.googleapis.com/auth/drive.file"
MULTIPART_LIMIT = 5 * 1024 * 1024
DEFAULT_CREDENTIALS = os.path.join(
    os.path.expanduser("~"), ".config", "darrencode", "drive-credentials.json"
)
DEFAULT_TOKEN_FILE = os.path.join(
    os.path.expanduser("~"), ".config", "darrencode", "drive-token"
)


class DriveError(Exception):
    pass


def load_access_token(args):
    """Access token from a token file, env, or a refresh-token exchange."""
    if args.token_file or (not args.credentials_file and os.environ.get("SUPERHIVE_DRIVE_TOKEN")):
        path = args.token_file
        if path:
            # A token file is a credential like the credentials file: it
            # must be readable by its owner only, and it must hold a token.
            if not os.path.exists(path):
                raise DriveError(
                    "token file %s does not exist. Run: "
                    "python3 drive_auth.py signin" % path
                )
            mode = os.stat(path).st_mode
            if mode & (stat.S_IRGRP | stat.S_IWGRP | stat.S_IROTH | stat.S_IWOTH):
                raise DriveError(
                    "refusing to read token file %s: it is group or world "
                    "readable. Run: chmod 600 %s" % (path, path)
                )
            with open(path, encoding="utf-8") as handle:
                token = handle.read().strip()
            if not token:
                raise DriveError("token file %s is empty." % path)
            return token
        token = os.environ["SUPERHIVE_DRIVE_TOKEN"].strip()
        if not token:
            raise DriveError("SUPERHIVE_DRIVE_TOKEN is set but empty.")
        return token
    path = args.credentials_file or DEFAULT_CREDENTIALS
    if not os.path.isfile(path):
        raise DriveError(
            "no credentials file found at %s and no access token given. "
            "Run: python3 drive_auth.py signin" % path
        )
    mode = os.stat(path).st_mode
    if mode & (stat.S_IRGRP | stat.S_IWGRP | stat.S_IROTH | stat.S_IWOTH):
        raise DriveError(
            "refusing to read credentials file %s: it is group or world "
            "readable. Run: chmod 600 %s" % (path, path)
        )
    try:
        with open(path, encoding="utf-8") as handle:
            creds = json.load(handle)
    except ValueError as exc:
        raise DriveError(
            "credentials file %s is not valid JSON: %s. Run signin again: "
            "python3 drive_auth.py signin" % (path, exc)
        ) from exc
    for key in ("client_id", "refresh_token"):
        if not creds.get(key):
            raise DriveError("credentials file %s is missing %r" % (path, key))
    return exchange_refresh_token(creds)


def exchange_refresh_token(creds, token_url=TOKEN_URL):
    body = {
        "client_id": creds["client_id"],
        "refresh_token": creds["refresh_token"],
        "grant_type": "refresh_token",
    }
    if creds.get("client_secret"):
        body["client_secret"] = creds["client_secret"]
    body = urllib.parse.urlencode(body).encode("utf-8")
    request = urllib.request.Request(
        token_url, data=body, headers={"Content-Type": "application/x-www-form-urlencoded"}
    )
    try:
        with urllib.request.urlopen(request, timeout=30) as response:
            payload = json.load(response)
    except urllib.error.HTTPError as exc:
        raise DriveError(
            "refresh-token exchange failed (HTTP %d). The refresh token may "
            "be expired or revoked; sign in again: python3 drive_auth.py signin"
            % exc.code
        ) from exc
    except (urllib.error.URLError, OSError, ValueError) as exc:
        raise DriveError(
            "refresh-token exchange failed: could not reach the token "
            "endpoint (%s). Check the network and try again." % exc
        ) from exc
    except Exception as exc:
        raise DriveError(
            "refresh-token exchange failed: the token endpoint answer could "
            "not be read (%s)." % exc
        ) from exc
    token = payload.get("access_token")
    if not token:
        raise DriveError("token endpoint returned no access_token")
    return token


def drive_request(method, url, token, data=None, headers=None, timeout=120):
    request = urllib.request.Request(url, data=data, method=method)
    request.add_header("Authorization", "Bearer %s" % token)
    for key, value in (headers or {}).items():
        request.add_header(key, value)
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            return response.status, response.read(), response.headers
    except urllib.error.HTTPError as exc:
        detail = exc.read().decode("utf-8", "replace")[:500]
        if exc.code == 401:
            raise DriveError(
                "Drive rejected the token (HTTP 401). Sign in again: "
                "python3 drive_auth.py signin"
            ) from exc
        if exc.code == 403:
            raise DriveError(
                "Drive refused the request (HTTP 403). Check the %s scope "
                "was granted. Server said: %s" % (SCOPE, detail)
            ) from exc
        raise DriveError("Drive request failed (HTTP %d): %s" % (exc.code, detail)) from exc
    except urllib.error.URLError as exc:
        raise DriveError(
            "Drive request failed: could not reach Google (%s). Check the "
            "network and try again." % exc
        ) from exc
    except Exception as exc:
        raise DriveError("Drive request failed: %s" % exc) from exc


def drive_json(method, url, token, data=None, headers=None):
    _status, body, _headers = drive_request(method, url, token, data, headers)
    if not body:
        return {}
    try:
        return json.loads(body.decode("utf-8"))
    except ValueError as exc:
        raise DriveError("Drive answered with invalid JSON: %s" % exc) from exc


def find_or_create_folder(token, folder_name=FOLDER_NAME):
    query = (
        "name = '%s' and mimeType = '%s' and trashed = false"
        % (folder_name.replace("'", "\\'"), FOLDER_MIME)
    )
    url = "%s/files?q=%s&fields=files(id,name)&pageSize=10" % (
        DRIVE_API,
        urllib.parse.quote(query),
    )
    result = drive_json("GET", url, token)
    files = result.get("files", [])
    if files:
        return files[0]["id"]
    metadata = json.dumps({"name": folder_name, "mimeType": FOLDER_MIME}).encode("utf-8")
    created = drive_json(
        "POST",
        "%s/files?fields=id" % DRIVE_API,
        token,
        data=metadata,
        headers={"Content-Type": "application/json; charset=UTF-8"},
    )
    return created["id"]


def upload_multipart(token, folder_id, archive_path, name):
    with open(archive_path, "rb") as handle:
        file_bytes = handle.read()
    boundary = "superhive-backup-boundary"
    metadata = json.dumps({"name": name, "parents": [folder_id]}).encode("utf-8")
    body = (
        b"--" + boundary.encode() + b"\r\n"
        b"Content-Type: application/json; charset=UTF-8\r\n\r\n"
        + metadata + b"\r\n"
        b"--" + boundary.encode() + b"\r\n"
        b"Content-Type: application/gzip\r\n\r\n"
        + file_bytes + b"\r\n"
        b"--" + boundary.encode() + b"--"
    )
    url = "%s/files?uploadType=multipart&fields=id,name,size,createdTime" % UPLOAD_API
    return drive_json(
        "POST",
        url,
        token,
        data=body,
        headers={"Content-Type": "multipart/related; boundary=%s" % boundary},
    )


def upload_resumable(token, folder_id, archive_path, name):
    metadata = json.dumps(
        {"name": name, "parents": [folder_id], "mimeType": "application/gzip"}
    ).encode("utf-8")
    url = "%s/files?uploadType=resumable&fields=id,name,size,createdTime" % UPLOAD_API
    _status, _body, headers = drive_request(
        "POST",
        url,
        token,
        data=metadata,
        headers={"Content-Type": "application/json; charset=UTF-8"},
    )
    session_url = headers.get("Location")
    if not session_url:
        raise DriveError("Drive gave no resumable session URL")
    size = os.path.getsize(archive_path)
    with open(archive_path, "rb") as handle:
        file_bytes = handle.read()
    _status, body, _headers = drive_request(
        "PUT",
        session_url,
        token,
        data=file_bytes,
        headers={
            "Content-Length": str(size),
            "Content-Range": "bytes 0-%d/%d" % (size - 1, size),
        },
    )
    return json.loads(body.decode("utf-8"))


def list_backups(token, folder_id):
    query = "'%s' in parents and trashed = false" % folder_id
    url = "%s/files?q=%s&orderBy=createdTime desc&fields=files(id,name,size,createdTime)&pageSize=20" % (
        DRIVE_API,
        urllib.parse.quote(query),
    )
    return drive_json("GET", url, token).get("files", [])


def download_file(token, file_id, out_path):
    url = "%s/files/%s?alt=media" % (DRIVE_API, urllib.parse.quote(file_id))
    request = urllib.request.Request(url, method="GET")
    request.add_header("Authorization", "Bearer %s" % token)
    try:
        with urllib.request.urlopen(request, timeout=300) as response, open(out_path, "wb") as out:
            while True:
                chunk = response.read(1024 * 1024)
                if not chunk:
                    break
                out.write(chunk)
    except urllib.error.HTTPError as exc:
        # A failed download must not leave a partial file behind: the next
        # step is verify before restore, and a half-written archive at the
        # expected path would be restored by mistake or fail confusingly.
        try:
            os.unlink(out_path)
        except OSError:
            pass
        if exc.code == 401:
            raise DriveError(
                "Drive rejected the token (HTTP 401). Get a fresh access token."
            ) from exc
        raise DriveError("Drive download failed (HTTP %d)" % exc.code) from exc
    except (urllib.error.URLError, OSError) as exc:
        try:
            os.unlink(out_path)
        except OSError:
            pass
        raise DriveError("Drive download failed: %s" % exc) from exc
    except Exception as exc:
        try:
            os.unlink(out_path)
        except OSError:
            pass
        raise DriveError("Drive download failed: %s" % exc) from exc
    return out_path


def cmd_upload(args):
    token = load_access_token(args)
    folder_id = find_or_create_folder(token, args.folder_name)
    name = args.name or os.path.basename(args.archive)
    size = os.path.getsize(args.archive)
    if size <= MULTIPART_LIMIT:
        result = upload_multipart(token, folder_id, args.archive, name)
    else:
        result = upload_resumable(token, folder_id, args.archive, name)
    print("uploaded %s (%d bytes) to Drive folder %r" % (name, size, args.folder_name))
    print("  file id: %s" % result.get("id"))
    print("  created: %s" % result.get("createdTime"))
    return 0


def cmd_list(args):
    token = load_access_token(args)
    folder_id = find_or_create_folder(token, args.folder_name)
    files = list_backups(token, folder_id)
    if args.json:
        print(json.dumps(files))
        return 0
    if not files:
        print("no backups in Drive folder %r yet" % args.folder_name)
        return 0
    print("backups in Drive folder %r:" % args.folder_name)
    for item in files:
        print("  %s  %s bytes  id %s"
              % (item.get("createdTime"), item.get("size"), item.get("id")))
        print("    %s" % item.get("name"))
    return 0


def cmd_download(args):
    token = load_access_token(args)
    folder_id = find_or_create_folder(token, args.folder_name)
    files = list_backups(token, folder_id)
    target = None
    if args.file_id:
        target = {"id": args.file_id, "name": args.file_id}
    elif args.name:
        for item in files:
            if item["name"] == args.name:
                target = item
                break
        if target is None:
            print("no backup named %r in Drive folder %r" % (args.name, args.folder_name),
                  file=sys.stderr)
            return 1
    else:
        if not files:
            print("no backups in Drive folder %r yet" % args.folder_name, file=sys.stderr)
            return 1
        target = files[0]
    download_file(token, target["id"], args.out)
    print("downloaded %s (%d bytes) to %s"
          % (target["name"], os.path.getsize(args.out), args.out))
    print("Verify it before restoring: python3 superhive_backup.py verify --archive %s"
          % args.out)
    return 0


def add_auth_args(parser):
    group = parser.add_argument_group("authorization (one of these)")
    group.add_argument("--token-file", default=None,
                       help="file holding a fresh access token (0600)")
    group.add_argument("--credentials-file", default=None,
                       help="JSON with client_id, client_secret, refresh_token")
    parser.add_argument("--folder-name", default=FOLDER_NAME)


def main(argv=None):
    parser = argparse.ArgumentParser(
        description="Upload, list, and download SuperHive backups on Google Drive."
    )
    sub = parser.add_subparsers(dest="command", required=True)

    p_upload = sub.add_parser("upload", help="upload a backup archive to Drive")
    p_upload.add_argument("--archive", required=True)
    p_upload.add_argument("--name", default=None, help="Drive file name (default: archive basename)")
    add_auth_args(p_upload)
    p_upload.set_defaults(func=cmd_upload)

    p_list = sub.add_parser("list", help="list backups in the Drive folder")
    p_list.add_argument("--json", action="store_true",
                        help="print the backups as JSON instead of text")
    add_auth_args(p_list)
    p_list.set_defaults(func=cmd_list)

    p_download = sub.add_parser("download", help="download a backup (newest, or by name or id)")
    p_download.add_argument("--name", default=None)
    p_download.add_argument("--file-id", default=None)
    p_download.add_argument("--out", required=True)
    add_auth_args(p_download)
    p_download.set_defaults(func=cmd_download)

    args = parser.parse_args(argv)
    try:
        return args.func(args)
    except DriveError as exc:
        print("error: %s" % exc, file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
