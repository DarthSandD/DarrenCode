#!/usr/bin/env python3
"""Sign in to Google Drive for the SuperHive backup, with one tap.

This is the only sign-in step Darren does. Run:

  python3 drive_auth.py signin

It prints a Google sign-in link. Darren taps it, signs in with the
Google account whose Drive should hold the backups, and grants Drive
access. Google sends the browser back to a loopback address on this
phone (http://127.0.0.1:<port>), this script catches the authorization
code there, exchanges it for tokens, and stores the refresh token in
app-private storage at ~/.config/darrencode/drive-credentials.json
(mode 0600). No Google Cloud Console, no OAuth Playground, no token
to copy by hand. After that, drive_sync.py upload, list, and download
work without another sign-in.

How it works, in one paragraph: this is the OAuth 2.0 installed-app
flow with PKCE, as documented by Google. The authorization request
goes to accounts.google.com with response_type=code, the narrow scope
https://www.googleapis.com/auth/drive.file, access_type=offline (so a
refresh token is returned), prompt=consent, and a S256 code challenge.
The redirect is a loopback address, which Google allows for a Desktop
app client on any port, so no exact redirect URI has to be registered.
The code exchange goes to the Google token endpoint with the PKCE
code_verifier, and the client secret only if the developer config
provides one. The refresh token is stored at 0600 and never printed.

The OAuth client itself is pre-configured by the developer, once, in
drive_oauth_client.json next to this script. Darren never edits that
file. See README.md, section "One-time developer setup", for the exact
steps. If the client ID there is still the placeholder, signin refuses
with a clear message instead of sending Darren to a broken Google page.

Standard library only (urllib, http.server, secrets). No Google
client library install needed.

Commands:
  python3 drive_auth.py signin [--timeout SECONDS]
  python3 drive_auth.py build-url
      Print the Google sign-in URL without opening a browser or
      starting a server. Useful to check the flow by hand.
  python3 drive_auth.py status [--live]
      Report whether a stored credential exists and is readable.
      With --live, also exchange the refresh token and confirm
      Drive answers (needs network).
"""

import argparse
import base64
import hashlib
import http.server
import json
import os
import secrets
import shutil
import stat
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

AUTH_URL = "https://accounts.google.com/o/oauth2/v2/auth"
TOKEN_URL = "https://oauth2.googleapis.com/token"
DRIVE_FILES_URL = "https://www.googleapis.com/drive/v3/files"
SCOPE = "https://www.googleapis.com/auth/drive.file"

HERE = os.path.dirname(os.path.abspath(__file__))
DEFAULT_CLIENT_CONFIG = os.path.join(HERE, "drive_oauth_client.json")
DEFAULT_CREDENTIALS = os.path.join(
    os.path.expanduser("~"), ".config", "darrencode", "drive-credentials.json"
)
CLIENT_ID_PLACEHOLDER = "REPLACE-ME.apps.googleusercontent.com"
SIGNIN_TIMEOUT_SECONDS = 300


class AuthError(Exception):
    pass


def load_client_config(path):
    """Client ID (required) and client secret (optional) from one file."""
    if not os.path.isfile(path):
        raise AuthError(
            "no OAuth client config at %s. The developer fills it once "
            "(see README.md, one-time developer setup)." % path
        )
    try:
        with open(path, encoding="utf-8") as handle:
            config = json.load(handle)
    except (OSError, ValueError) as exc:
        raise AuthError(
            "OAuth client config at %s cannot be read: %s" % (path, exc)
        ) from exc
    client_id = (config.get("client_id") or "").strip()
    if not client_id or client_id == CLIENT_ID_PLACEHOLDER:
        raise AuthError(
            "the OAuth client ID in %s is still the placeholder. The "
            "developer fills it once (see README.md, one-time developer "
            "setup). Darren cannot sign in until that is done." % path
        )
    return client_id, (config.get("client_secret") or "").strip()


def new_code_verifier():
    """A PKCE code verifier: 43 URL-safe characters, no padding."""
    return secrets.token_urlsafe(32)


def code_challenge(verifier):
    """S256 code challenge for a verifier, base64url without padding."""
    digest = hashlib.sha256(verifier.encode("ascii")).digest()
    return base64.urlsafe_b64encode(digest).rstrip(b"=").decode("ascii")


def build_auth_url(client_id, redirect_uri, verifier, state):
    """Google sign-in URL for the installed-app flow with PKCE."""
    params = {
        "client_id": client_id,
        "redirect_uri": redirect_uri,
        "response_type": "code",
        "scope": SCOPE,
        "access_type": "offline",
        "prompt": "consent",
        "code_challenge": code_challenge(verifier),
        "code_challenge_method": "S256",
        "state": state,
    }
    return AUTH_URL + "?" + urllib.parse.urlencode(params)


class _CallbackHandler(http.server.BaseHTTPRequestHandler):
    """One-shot loopback callback: capture ?code= and ?state=, then stop."""

    server_version = "DarrenCodeDriveAuth/1.0"

    def do_GET(self):  # noqa: N802 - http.server naming
        query = urllib.parse.parse_qs(urllib.parse.urlparse(self.path).query)
        # Only a real sign-in reply counts. A stray request (a favicon fetch,
        # a probe, a mistyped URL) carries no code and no error, so it is
        # answered 404 and the wait goes on; accepting it would end the run
        # with an empty code before Google ever replied.
        if "code" not in query and "error" not in query:
            body = b"Not found."
            self.send_response(404)
            self.send_header("Content-Type", "text/plain; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        result = {}
        if "error" in query:
            result["error"] = query["error"][0]
            result["error_description"] = query.get("error_description", [""])[0]
        else:
            result["code"] = query.get("code", [""])[0]
            result["state"] = query.get("state", [""])[0]
        self.server.auth_result = result
        body = (
            "<html><body><h1>Signed in.</h1>"
            "<p>You can close this tab and go back to DarrenCode.</p>"
            "</body></html>"
        ).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args):  # keep the terminal quiet
        pass


def wait_for_code(server, expected_state, timeout):
    """Serve the loopback callback until a code arrives or time runs out.

    The server is already bound (its port is the redirect URI). This
    function only serves requests on it, then closes it.
    """
    server.timeout = 1
    server.auth_result = None
    deadline = time.time() + timeout
    try:
        while server.auth_result is None and time.time() < deadline:
            server.handle_request()
    finally:
        server.server_close()
    result = server.auth_result
    if result is None:
        raise AuthError(
            "timed out after %d seconds waiting for the Google sign-in. "
            "Run signin again and complete the sign-in in the browser."
            % timeout
        )
    if "error" in result:
        raise AuthError(
            "Google sign-in failed: %s%s"
            % (
                result["error"],
                (" (%s)" % result["error_description"])
                if result.get("error_description")
                else "",
            )
        )
    if result.get("state") != expected_state:
        raise AuthError(
            "the sign-in reply did not match this run (state mismatch). "
            "Run signin again."
        )
    code = result.get("code") or ""
    if not code:
        raise AuthError("Google sent no authorization code. Run signin again.")
    return code


def open_url(url):
    """Open a URL in the system browser, if an opener exists."""
    for opener in ("termux-open-url", "xdg-open", "open"):
        path = shutil.which(opener)
        if path:
            try:
                subprocess.Popen(
                    [path, url],
                    stdout=subprocess.DEVNULL,
                    stderr=subprocess.DEVNULL,
                )
                return True
            except OSError:
                continue
    return False


def exchange_code(client_id, client_secret, code, redirect_uri, verifier,
                  token_url=TOKEN_URL):
    """Exchange an authorization code for access and refresh tokens."""
    body = {
        "code": code,
        "client_id": client_id,
        "redirect_uri": redirect_uri,
        "grant_type": "authorization_code",
        "code_verifier": verifier,
    }
    if client_secret:
        body["client_secret"] = client_secret
    data = urllib.parse.urlencode(body).encode("utf-8")
    request = urllib.request.Request(
        token_url, data=data,
        headers={"Content-Type": "application/x-www-form-urlencoded"},
    )
    try:
        with urllib.request.urlopen(request, timeout=30) as response:
            payload = json.load(response)
    except urllib.error.HTTPError as exc:
        detail = ""
        try:
            body = exc.read().decode("utf-8", "replace")
            parsed = json.loads(body)
            detail = parsed.get("error_description") or parsed.get("error") or body[:300]
        except Exception:
            detail = ""
        raise AuthError(
            "token exchange failed (HTTP %d)%s. The code may have expired; "
            "run signin again."
            % (exc.code, (": " + detail) if detail else "")
        ) from exc
    except (urllib.error.URLError, OSError, ValueError) as exc:
        raise AuthError(
            "token exchange failed: could not reach the token endpoint (%s). "
            "Check the network and run signin again." % exc
        ) from exc
    except Exception as exc:
        raise AuthError(
            "token exchange failed: the token endpoint answer could not be "
            "read (%s). Run signin again." % exc
        ) from exc
    access_token = payload.get("access_token")
    if not access_token:
        raise AuthError("token endpoint returned no access_token")
    return access_token, payload.get("refresh_token")


def save_credentials(path, client_id, client_secret, refresh_token):
    """Write the credentials file at 0600. Never prints a token."""
    parent = os.path.dirname(path)
    os.makedirs(parent, mode=0o700, exist_ok=True)
    os.chmod(parent, 0o700)
    data = {
        "client_id": client_id,
        "client_secret": client_secret,
        "refresh_token": refresh_token,
    }
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    try:
        handle = os.fdopen(fd, "w", encoding="utf-8")
    except BaseException:
        os.close(fd)
        raise
    with handle:
        json.dump(data, handle, indent=2)
        handle.write("\n")
        handle.flush()
        os.fsync(handle.fileno())
    os.chmod(path, 0o600)
    return path


def load_stored_credentials(path):
    """Stored credentials file, or None. Refuses a readable-by-others file."""
    if not os.path.isfile(path):
        return None
    mode = os.stat(path).st_mode
    if mode & (stat.S_IRGRP | stat.S_IWGRP | stat.S_IROTH | stat.S_IWOTH):
        raise AuthError(
            "refusing to read credentials file %s: it is group or world "
            "readable. Run: chmod 600 %s" % (path, path)
        )
    with open(path, encoding="utf-8") as handle:
        try:
            creds = json.load(handle)
        except ValueError as exc:
            raise AuthError(
                "credentials file %s is not valid JSON: %s. Run signin again."
                % (path, exc)
            ) from exc
    if not creds.get("client_id") or not creds.get("refresh_token"):
        return None
    return creds


def confirm_drive_access(access_token):
    """Cheap Drive call to confirm the token and the scope work."""
    url = DRIVE_FILES_URL + "?pageSize=1&fields=files(id)"
    request = urllib.request.Request(url, method="GET")
    request.add_header("Authorization", "Bearer %s" % access_token)
    with urllib.request.urlopen(request, timeout=30) as response:
        json.load(response)
    return True


def cmd_whoami(args):
    """Print the signed-in Google account as JSON, for the editor UI.

    Always prints one JSON object and exits 0, so the caller can read the
    status without parsing error text. {"signed_in": false} with a reason
    covers every failure: no credentials file, an incomplete file, a
    revoked refresh token, or no network. No token is ever printed.
    """
    path = args.credentials_file
    if not os.path.isfile(path):
        print(json.dumps({
            "signed_in": False,
            "reason": "no credentials file at %s. Run: python3 drive_auth.py signin" % path,
        }))
        return 0
    try:
        creds = load_stored_credentials(path)
    except AuthError as exc:
        print(json.dumps({"signed_in": False, "reason": str(exc)}))
        return 0
    if creds is None:
        print(json.dumps({
            "signed_in": False,
            "reason": "credentials file at %s is incomplete. Run: python3 drive_auth.py signin" % path,
        }))
        return 0
    sys.path.insert(0, HERE)
    import drive_sync  # noqa: E402 - local import after path setup

    sync_args = argparse.Namespace(token_file=None, credentials_file=path)
    try:
        token = drive_sync.load_access_token(sync_args)
        about = drive_sync.drive_json(
            "GET",
            drive_sync.DRIVE_API + "/about?fields=user(emailAddress,displayName)",
            token,
        )
        user = about.get("user") or {}
        email = user.get("emailAddress")
        if not email:
            print(json.dumps({
                "signed_in": False,
                "reason": "Drive answered without an account email. Run: python3 drive_auth.py signin",
            }))
            return 0
        print(json.dumps({
            "signed_in": True,
            "email": email,
            "display_name": user.get("displayName") or "",
        }))
        return 0
    except Exception as exc:
        print(json.dumps({"signed_in": False, "reason": str(exc)}))
        return 0


def cmd_signin(args):
    client_id, client_secret = load_client_config(args.client_config)
    verifier = new_code_verifier()
    state = secrets.token_urlsafe(16)
    try:
        server = http.server.HTTPServer(("127.0.0.1", 0), _CallbackHandler)
    except OSError as exc:
        raise AuthError(
            "could not open a loopback port for the sign-in reply (%s). "
            "Close the app holding the port and run signin again." % exc
        ) from exc
    port = server.server_address[1]
    redirect_uri = "http://127.0.0.1:%d" % port
    url = build_auth_url(client_id, redirect_uri, verifier, state)
    print("Sign in with Google at this link:")
    print(url)
    opened = open_url(url)
    if opened:
        print("(Opened in the browser. If it did not open, tap the link above.)")
    else:
        print("(No browser opener found. Tap or paste the link above.)")
    print("Waiting for the sign-in to finish (up to %d seconds)..."
          % args.timeout)
    code = wait_for_code(server, state, args.timeout)
    access_token, refresh_token = exchange_code(
        client_id, client_secret, code, redirect_uri, verifier
    )
    if not refresh_token:
        stored = load_stored_credentials(args.credentials_file)
        if stored and stored.get("refresh_token"):
            refresh_token = stored["refresh_token"]
            print("Google returned no new refresh token; keeping the stored one.")
        else:
            raise AuthError(
                "Google returned no refresh token, so later uploads would "
                "need another sign-in. Revoke DarrenCode access at "
                "https://myaccount.google.com/permissions and run signin again."
            )
    save_credentials(
        args.credentials_file, client_id, client_secret, refresh_token
    )
    print("Signed in. Refresh token saved to %s (mode 0600)."
          % args.credentials_file)
    try:
        confirm_drive_access(access_token)
        print("Drive access confirmed for the DarrenCode SuperHive folder scope.")
    except Exception as exc:  # token saved; the check is best effort
        print("Warning: could not confirm Drive access (%s). The sign-in "
              "token was still saved; try an upload." % exc)
    return 0


def cmd_build_url(args):
    client_id, _secret = load_client_config(args.client_config)
    verifier = new_code_verifier()
    state = secrets.token_urlsafe(16)
    # A real ephemeral loopback port, not port 0: the URL printed here must
    # be one Google can actually send the browser back to, so it is built
    # from a port this machine just held, the way signin builds its own.
    server = None
    try:
        server = http.server.HTTPServer(("127.0.0.1", 0), _CallbackHandler)
        redirect_uri = "http://127.0.0.1:%d" % server.server_address[1]
    except OSError as exc:
        raise AuthError(
            "could not open a loopback port for the sign-in URL (%s)." % exc
        ) from exc
    finally:
        if server is not None:
            server.server_close()
    print(build_auth_url(client_id, redirect_uri, verifier, state))
    return 0


def cmd_status(args):
    path = args.credentials_file
    if not os.path.isfile(path):
        print("not signed in: no credentials file at %s" % path)
        print("Run: python3 drive_auth.py signin")
        return 1
    try:
        creds = load_stored_credentials(path)
    except AuthError as exc:
        print("error: %s" % exc)
        return 1
    if creds is None:
        print("credentials file at %s is incomplete." % path)
        print("Run: python3 drive_auth.py signin")
        return 1
    print("signed in: credentials file present at %s (mode 0600)." % path)
    if not args.live:
        print("Use --live to confirm the stored token still works.")
        return 0
    sys.path.insert(0, HERE)
    import drive_sync  # noqa: E402 - local import after path setup

    try:
        token = drive_sync.exchange_refresh_token(creds)
        confirm_drive_access(token)
    except Exception as exc:
        print("live check failed: %s" % exc)
        print("Run: python3 drive_auth.py signin")
        return 1
    print("live check passed: the stored token works and Drive answers.")
    return 0


def add_common_args(parser):
    parser.add_argument("--client-config", default=DEFAULT_CLIENT_CONFIG,
                        help="OAuth client config (default: %(default)s)")
    parser.add_argument("--credentials-file", default=DEFAULT_CREDENTIALS,
                        help="where the refresh token is stored (0600)")


def main(argv=None):
    parser = argparse.ArgumentParser(
        description="Sign in to Google Drive once for SuperHive backups."
    )
    sub = parser.add_subparsers(dest="command", required=True)

    p_signin = sub.add_parser("signin", help="sign in with Google (one tap)")
    p_signin.add_argument("--timeout", type=int, default=SIGNIN_TIMEOUT_SECONDS,
                          help="seconds to wait for the sign-in (default: %(default)s)")
    add_common_args(p_signin)
    p_signin.set_defaults(func=cmd_signin)

    p_url = sub.add_parser("build-url", help="print the sign-in URL and exit")
    add_common_args(p_url)
    p_url.set_defaults(func=cmd_build_url)

    p_status = sub.add_parser("status", help="report the stored sign-in state")
    p_status.add_argument("--live", action="store_true",
                          help="exchange the token and confirm Drive answers")
    add_common_args(p_status)
    p_status.set_defaults(func=cmd_status)

    p_whoami = sub.add_parser("whoami", help="print the signed-in Google account as JSON")
    add_common_args(p_whoami)
    p_whoami.set_defaults(func=cmd_whoami)

    args = parser.parse_args(argv)
    try:
        return args.func(args)
    except AuthError as exc:
        print("error: %s" % exc, file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
