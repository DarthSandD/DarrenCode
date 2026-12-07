#!/usr/bin/env python3
"""Tests for drive_auth.py (one-tap Google sign-in) and the drive_sync.py
refresh-token change, without any live Google call.

Everything network-facing runs against a local stub server. No real
user data is touched: config and credentials files live in a temporary
directory that is removed at the end.

Run from this directory:
  python3 test_drive_auth.py
Exit code 0 means every check passed.
"""

import base64
import hashlib
import http.server
import json
import os
import stat
import subprocess
import sys
import tempfile
import threading
import urllib.error
import urllib.parse
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

import drive_auth  # noqa: E402 - import after path setup
import drive_sync  # noqa: E402 - import after path setup

PASS = "PASS"
FAIL = "FAIL"
FAKE_CLIENT_ID = "123456789012-abcdefg1234567.apps.googleusercontent.com"
FAKE_SECRET = "GOCSPX-fakesecret"
FAKE_REFRESH = "1//fake-refresh-token"
FAKE_ACCESS = "ya29.fake-access-token"
FAKE_CODE = "4/0AX4XfWh-fake-auth-code"


def check(name, condition, detail=""):
    print("%s: %s%s" % (PASS if condition else FAIL, name,
                        (" - " + detail) if detail and not condition else ""))
    if not condition:
        raise AssertionError(name)


class _StubTokenHandler(http.server.BaseHTTPRequestHandler):
    """Records the token request body, answers with fake tokens."""

    def do_POST(self):  # noqa: N802 - http.server naming
        length = int(self.headers.get("Content-Length", 0))
        self.server.last_body = self.rfile.read(length).decode("utf-8")
        self.server.last_path = self.path
        payload = json.dumps({
            "access_token": FAKE_ACCESS,
            "refresh_token": FAKE_REFRESH,
            "expires_in": 3600,
            "token_type": "Bearer",
        }).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def log_message(self, *args):
        pass


def start_stub():
    server = http.server.HTTPServer(("127.0.0.1", 0), _StubTokenHandler)
    server.last_body = ""
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    return server, "http://127.0.0.1:%d/token" % server.server_address[1]


def test_pkce():
    verifier = drive_auth.new_code_verifier()
    check("verifier is 43 URL-safe chars", len(verifier) == 43
          and all(c.isalnum() or c in "-_" for c in verifier))
    expected = base64.urlsafe_b64encode(
        hashlib.sha256(verifier.encode("ascii")).digest()
    ).rstrip(b"=").decode("ascii")
    check("challenge is S256 of the verifier",
          drive_auth.code_challenge(verifier) == expected)
    check("challenge has no padding", "=" not in drive_auth.code_challenge(verifier))


def test_auth_url():
    verifier = drive_auth.new_code_verifier()
    url = drive_auth.build_auth_url(
        FAKE_CLIENT_ID, "http://127.0.0.1:45678", verifier, "test-state-1")
    parsed = urllib.parse.urlparse(url)
    params = urllib.parse.parse_qs(parsed.query)
    check("auth URL host is Google", parsed.netloc == "accounts.google.com")
    check("auth URL has the client ID",
          params.get("client_id") == [FAKE_CLIENT_ID])
    check("auth URL redirect is loopback",
          params.get("redirect_uri") == ["http://127.0.0.1:45678"])
    check("auth URL scope is drive.file only",
          params.get("scope") == [drive_auth.SCOPE])
    check("auth URL asks for a code", params.get("response_type") == ["code"])
    check("auth URL asks offline access", params.get("access_type") == ["offline"])
    check("auth URL forces consent", params.get("prompt") == ["consent"])
    check("auth URL uses S256 PKCE",
          params.get("code_challenge_method") == ["S256"]
          and params.get("code_challenge") == [drive_auth.code_challenge(verifier)])
    check("auth URL carries state", params.get("state") == ["test-state-1"])
    check("auth URL holds no token or secret",
          "refresh_token" not in url and "client_secret" not in url
          and FAKE_SECRET not in url)


def test_exchange_against_stub():
    server, stub_url = start_stub()
    try:
        access, refresh = drive_auth.exchange_code(
            FAKE_CLIENT_ID, "", FAKE_CODE, "http://127.0.0.1:45678",
            drive_auth.new_code_verifier(), token_url=stub_url)
        check("code exchange returns the stub tokens",
              access == FAKE_ACCESS and refresh == FAKE_REFRESH)
        body = urllib.parse.parse_qs(server.last_body)
        check("code exchange sends grant_type=authorization_code",
              body.get("grant_type") == ["authorization_code"])
        check("code exchange sends the code", body.get("code") == [FAKE_CODE])
        check("code exchange sends the client ID",
              body.get("client_id") == [FAKE_CLIENT_ID])
        check("code exchange sends the PKCE verifier",
              body.get("code_verifier") == [body["code_verifier"][0]]
              and len(body["code_verifier"][0]) == 43)
        check("code exchange omits an empty client secret",
              "client_secret" not in body)

        access2, _refresh2 = drive_auth.exchange_code(
            FAKE_CLIENT_ID, FAKE_SECRET, FAKE_CODE, "http://127.0.0.1:45678",
            drive_auth.new_code_verifier(), token_url=stub_url)
        check("code exchange with a secret still works", access2 == FAKE_ACCESS)
        body = urllib.parse.parse_qs(server.last_body)
        check("code exchange includes a configured secret",
              body.get("client_secret") == [FAKE_SECRET])

        token = drive_sync.exchange_refresh_token(
            {"client_id": FAKE_CLIENT_ID, "refresh_token": FAKE_REFRESH},
            token_url=stub_url)
        check("refresh exchange works without a secret", token == FAKE_ACCESS)
        body = urllib.parse.parse_qs(server.last_body)
        check("refresh exchange sends grant_type=refresh_token",
              body.get("grant_type") == ["refresh_token"])
        check("refresh exchange omits an empty client secret",
              "client_secret" not in body)

        token = drive_sync.exchange_refresh_token(
            {"client_id": FAKE_CLIENT_ID, "client_secret": FAKE_SECRET,
             "refresh_token": FAKE_REFRESH},
            token_url=stub_url)
        check("refresh exchange works with a secret", token == FAKE_ACCESS)
        body = urllib.parse.parse_qs(server.last_body)
        check("refresh exchange includes a configured secret",
              body.get("client_secret") == [FAKE_SECRET])
    finally:
        server.shutdown()
        server.server_close()


def test_credentials_file(tmpdir):
    path = os.path.join(tmpdir, "drive-credentials.json")
    import io
    import contextlib
    out = io.StringIO()
    with contextlib.redirect_stdout(out):
        drive_auth.save_credentials(path, FAKE_CLIENT_ID, "", FAKE_REFRESH)
    check("save writes nothing to stdout (no token printed)",
          out.getvalue() == "")
    mode = os.stat(path).st_mode
    check("credentials file is mode 0600",
          stat.S_IMODE(mode) == 0o600, oct(stat.S_IMODE(mode)))
    with open(path, encoding="utf-8") as handle:
        saved = json.load(handle)
    check("credentials file holds the refresh token",
          saved.get("refresh_token") == FAKE_REFRESH)
    check("credentials file holds the client ID",
          saved.get("client_id") == FAKE_CLIENT_ID)
    stored = drive_auth.load_stored_credentials(path)
    check("stored credentials load back",
          stored is not None and stored.get("refresh_token") == FAKE_REFRESH)


def test_placeholder_rejected(tmpdir):
    placeholder = os.path.join(tmpdir, "placeholder-client.json")
    with open(placeholder, "w", encoding="utf-8") as handle:
        json.dump({"client_id": drive_auth.CLIENT_ID_PLACEHOLDER,
                   "client_secret": ""}, handle)
    try:
        drive_auth.load_client_config(placeholder)
        check("placeholder client ID is rejected", False, "no error raised")
    except drive_auth.AuthError as exc:
        check("placeholder client ID is rejected",
              "placeholder" in str(exc).lower()
              and "developer" in str(exc).lower())
    shipped = os.path.join(HERE, "drive_oauth_client.json")
    shipped_id, shipped_secret = drive_auth.load_client_config(shipped)
    check("shipped client config loads with a real client ID",
          shipped_id.endswith(".apps.googleusercontent.com")
          and shipped_id != drive_auth.CLIENT_ID_PLACEHOLDER
          and shipped_secret == "")
    good = os.path.join(tmpdir, "client.json")
    with open(good, "w", encoding="utf-8") as handle:
        json.dump({"client_id": FAKE_CLIENT_ID, "client_secret": ""}, handle)
    client_id, secret = drive_auth.load_client_config(good)
    check("a filled client config loads",
          client_id == FAKE_CLIENT_ID and secret == "")


def test_loopback_callback():
    server = http.server.HTTPServer(("127.0.0.1", 0), drive_auth._CallbackHandler)
    port = server.server_address[1]
    result = {}

    def run():
        try:
            result["code"] = drive_auth.wait_for_code(server, "state-9", 10)
        except Exception as exc:  # noqa: BLE001 - record for the check
            result["error"] = exc

    thread = threading.Thread(target=run, daemon=True)
    thread.start()
    url = "http://127.0.0.1:%d/?code=%s&state=%s" % (port, FAKE_CODE, "state-9")
    with urllib.request.urlopen(url, timeout=5) as response:
        body = response.read().decode("utf-8")
    thread.join(timeout=10)
    check("loopback callback returns the code",
          result.get("code") == FAKE_CODE, str(result))
    check("loopback callback answers with a close-the-tab page",
          "close this tab" in body)

    server2 = http.server.HTTPServer(("127.0.0.1", 0), drive_auth._CallbackHandler)
    port2 = server2.server_address[1]
    result2 = {}

    def run2():
        try:
            result2["code"] = drive_auth.wait_for_code(server2, "state-9", 10)
        except Exception as exc:  # noqa: BLE001 - record for the check
            result2["error"] = exc

    thread2 = threading.Thread(target=run2, daemon=True)
    thread2.start()
    url2 = "http://127.0.0.1:%d/?code=%s&state=%s" % (port2, FAKE_CODE, "wrong-state")
    with urllib.request.urlopen(url2, timeout=5) as response:
        response.read()
    thread2.join(timeout=10)
    check("state mismatch is rejected",
          isinstance(result2.get("error"), drive_auth.AuthError)
          and "state mismatch" in str(result2["error"]), str(result2))


def test_stray_request_ignored():
    """A request with no code and no error must not end the sign-in wait."""
    server = http.server.HTTPServer(("127.0.0.1", 0), drive_auth._CallbackHandler)
    port = server.server_address[1]
    result = {}

    def run():
        try:
            result["code"] = drive_auth.wait_for_code(server, "state-9", 10)
        except Exception as exc:  # noqa: BLE001 - record for the check
            result["error"] = exc

    thread = threading.Thread(target=run, daemon=True)
    thread.start()
    try:
        with urllib.request.urlopen(
                "http://127.0.0.1:%d/favicon.ico" % port, timeout=5) as response:
            stray_status = response.status
            response.read()
    except urllib.error.HTTPError as exc:
        stray_status = exc.code
        exc.read()
    check("stray request answers 404, not a sign-in page", stray_status == 404)
    check("stray request does not end the wait",
          "code" not in result and "error" not in result)
    url = "http://127.0.0.1:%d/?code=%s&state=%s" % (port, FAKE_CODE, "state-9")
    with urllib.request.urlopen(url, timeout=5) as response:
        response.read()
    thread.join(timeout=10)
    check("real callback still returns the code after a stray request",
          result.get("code") == FAKE_CODE, str(result))


def test_malformed_config_and_credentials(tmpdir):
    bad_config = os.path.join(tmpdir, "bad-client.json")
    with open(bad_config, "w", encoding="utf-8") as handle:
        handle.write("{not json")
    try:
        drive_auth.load_client_config(bad_config)
        check("malformed client config raises AuthError, not a traceback",
              False, "no error raised")
    except drive_auth.AuthError as exc:
        check("malformed client config raises AuthError, not a traceback",
              "not valid" in str(exc).lower() or "cannot be read" in str(exc).lower())
    bad_creds = os.path.join(tmpdir, "bad-creds.json")
    with open(bad_creds, "w", encoding="utf-8") as handle:
        os.chmod(bad_creds, 0o600)
        handle.write("{not json")
    try:
        drive_auth.load_stored_credentials(bad_creds)
        check("malformed credentials file raises AuthError, not a traceback",
              False, "no error raised")
    except drive_auth.AuthError as exc:
        check("malformed credentials file raises AuthError, not a traceback",
              "not valid json" in str(exc).lower())


def test_token_file_mode(tmpdir):
    """A group-readable token file must be refused, like the credentials file."""
    import argparse
    loose = os.path.join(tmpdir, "token-loose")
    with open(loose, "w", encoding="utf-8") as handle:
        handle.write(FAKE_ACCESS)
    os.chmod(loose, 0o644)
    args = argparse.Namespace(token_file=loose, credentials_file=None)
    try:
        drive_sync.load_access_token(args)
        check("group-readable token file is refused", False, "no error raised")
    except drive_sync.DriveError as exc:
        check("group-readable token file is refused",
              "group or world readable" in str(exc))
    good = os.path.join(tmpdir, "token-good")
    with open(good, "w", encoding="utf-8") as handle:
        handle.write(FAKE_ACCESS)
    os.chmod(good, 0o600)
    args = argparse.Namespace(token_file=good, credentials_file=None)
    check("a 0600 token file loads",
          drive_sync.load_access_token(args) == FAKE_ACCESS)


def test_whoami(tmpdir):
    """whoami prints the signed-in account as JSON, never a token."""
    import contextlib
    import io

    creds = os.path.join(tmpdir, "whoami-creds.json")
    out = io.StringIO()
    with contextlib.redirect_stdout(out):
        code = drive_auth.main(["whoami", "--credentials-file", creds])
    result = json.loads(out.getvalue())
    check("whoami reports not signed in without a credentials file",
          code == 0 and result.get("signed_in") is False, out.getvalue())

    with open(creds, "w", encoding="utf-8") as handle:
        json.dump({"client_id": FAKE_CLIENT_ID, "client_secret": "",
                   "refresh_token": FAKE_REFRESH}, handle)
    os.chmod(creds, 0o600)
    real_load = drive_sync.load_access_token
    real_json = drive_sync.drive_json
    try:
        drive_sync.load_access_token = lambda args: FAKE_ACCESS
        drive_sync.drive_json = lambda method, url, token: {
            "user": {"emailAddress": "darren@example.com", "displayName": "Darren"}}
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            code = drive_auth.main(["whoami", "--credentials-file", creds])
        result = json.loads(out.getvalue())
        check("whoami reports the signed-in account email",
              code == 0 and result.get("signed_in") is True
              and result.get("email") == "darren@example.com", out.getvalue())
        check("whoami never prints a token",
              FAKE_ACCESS not in out.getvalue() and FAKE_REFRESH not in out.getvalue())

        def failing_json(method, url, token):
            raise drive_sync.DriveError("Drive is down")
        drive_sync.drive_json = failing_json
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            code = drive_auth.main(["whoami", "--credentials-file", creds])
        result = json.loads(out.getvalue())
        check("whoami reports signed out when Drive fails",
              code == 0 and result.get("signed_in") is False
              and "Drive is down" in result.get("reason", ""), out.getvalue())
    finally:
        drive_sync.load_access_token = real_load
        drive_sync.drive_json = real_json


def test_cli(tmpdir):
    config = os.path.join(tmpdir, "client.json")
    with open(config, "w", encoding="utf-8") as handle:
        json.dump({"client_id": FAKE_CLIENT_ID, "client_secret": ""}, handle)
    proc = subprocess.run(
        [sys.executable, os.path.join(HERE, "drive_auth.py"), "build-url",
         "--client-config", config],
        capture_output=True, text=True, timeout=30)
    check("build-url exits 0", proc.returncode == 0, proc.stderr)
    check("build-url prints a Google sign-in URL",
          proc.stdout.startswith("https://accounts.google.com/o/oauth2/v2/auth?")
          and FAKE_CLIENT_ID in proc.stdout
          and "drive.file" in urllib.parse.unquote(proc.stdout))
    redirect = urllib.parse.parse_qs(
        urllib.parse.urlparse(proc.stdout.strip()).query).get("redirect_uri", [""])[0]
    check("build-url redirect is a real loopback port, not port 0",
          redirect.startswith("http://127.0.0.1:")
          and int(redirect.rsplit(":", 1)[1]) != 0, redirect)

    placeholder_config = os.path.join(tmpdir, "placeholder-client.json")
    with open(placeholder_config, "w", encoding="utf-8") as handle:
        json.dump({"client_id": drive_auth.CLIENT_ID_PLACEHOLDER,
                   "client_secret": ""}, handle)
    proc = subprocess.run(
        [sys.executable, os.path.join(HERE, "drive_auth.py"), "signin",
         "--client-config", placeholder_config,
         "--timeout", "1"],
        capture_output=True, text=True, timeout=30)
    check("signin with the placeholder config refuses before any browser",
          proc.returncode == 1 and "placeholder" in proc.stderr.lower(),
          proc.stderr[:200])
    proc = subprocess.run(
        [sys.executable, os.path.join(HERE, "drive_auth.py"), "signin",
         "--client-config", os.path.join(HERE, "drive_oauth_client.json"),
         "--timeout", "1"],
        capture_output=True, text=True, timeout=30)
    check("signin with the shipped real client ID gets past the config load",
          proc.returncode == 1 and "placeholder" not in proc.stderr.lower()
          and "timed out" in proc.stderr.lower(), proc.stderr[:200])

    creds = os.path.join(tmpdir, "creds.json")
    proc = subprocess.run(
        [sys.executable, os.path.join(HERE, "drive_auth.py"), "status",
         "--credentials-file", creds],
        capture_output=True, text=True, timeout=30)
    check("status reports not signed in without a file",
          proc.returncode == 1 and "not signed in" in proc.stdout.lower(),
          proc.stdout)


def main():
    tmpdir = tempfile.mkdtemp(prefix="drive-auth-test-")
    try:
        test_pkce()
        test_auth_url()
        test_exchange_against_stub()
        test_credentials_file(tmpdir)
        test_placeholder_rejected(tmpdir)
        test_loopback_callback()
        test_stray_request_ignored()
        test_malformed_config_and_credentials(tmpdir)
        test_token_file_mode(tmpdir)
        test_whoami(tmpdir)
        test_cli(tmpdir)
    finally:
        import shutil
        shutil.rmtree(tmpdir, ignore_errors=True)
    print("all drive_auth checks passed")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
