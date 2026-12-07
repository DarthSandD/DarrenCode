#!/usr/bin/env python3
"""Tests for drive_sync.py list --json, without any live Google call.

The Drive calls are stubbed in-process: load_access_token,
find_or_create_folder, and list_backups return canned values, so the only
thing under test is the --json output shape the editor UI parses.

Run from this directory:
  python3 test_drive_sync_list.py
Exit code 0 means every check passed.
"""

import contextlib
import io
import json
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

import drive_sync  # noqa: E402 - import after path setup

PASS = "PASS"
FAIL = "FAIL"

FAKE_FILES = [
    {"id": "id-new", "name": "superhive-backup-phone-20261207.tar.gz",
     "size": "12345", "createdTime": "2026-12-07T04:00:00.000Z"},
    {"id": "id-old", "name": "superhive-backup-phone-20261206.tar.gz",
     "size": "12000", "createdTime": "2026-12-06T04:00:00.000Z"},
]


def check(name, condition, detail=""):
    print("%s: %s%s" % (PASS if condition else FAIL, name,
                        (" - " + detail) if detail and not condition else ""))
    if not condition:
        raise AssertionError(name)


def test_list_json():
    real_load = drive_sync.load_access_token
    real_folder = drive_sync.find_or_create_folder
    real_list = drive_sync.list_backups
    try:
        drive_sync.load_access_token = lambda args: "fake-access-token"
        drive_sync.find_or_create_folder = lambda token, name: "fake-folder-id"
        drive_sync.list_backups = lambda token, folder_id: list(FAKE_FILES)
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            code = drive_sync.main(["list", "--json"])
        parsed = json.loads(out.getvalue())
        check("list --json exits 0", code == 0)
        check("list --json prints a JSON array",
              isinstance(parsed, list) and len(parsed) == 2, out.getvalue())
        check("list --json newest first",
              parsed[0]["name"] == FAKE_FILES[0]["name"]
              and parsed[0]["createdTime"] == FAKE_FILES[0]["createdTime"])
        check("list --json keeps id, size, createdTime",
              parsed[0]["id"] == "id-new" and parsed[0]["size"] == "12345")
    finally:
        drive_sync.load_access_token = real_load
        drive_sync.find_or_create_folder = real_folder
        drive_sync.list_backups = real_list


def test_list_json_empty():
    real_load = drive_sync.load_access_token
    real_folder = drive_sync.find_or_create_folder
    real_list = drive_sync.list_backups
    try:
        drive_sync.load_access_token = lambda args: "fake-access-token"
        drive_sync.find_or_create_folder = lambda token, name: "fake-folder-id"
        drive_sync.list_backups = lambda token, folder_id: []
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            code = drive_sync.main(["list", "--json"])
        check("list --json with no backups prints an empty array",
              code == 0 and json.loads(out.getvalue()) == [], out.getvalue())
    finally:
        drive_sync.load_access_token = real_load
        drive_sync.find_or_create_folder = real_folder
        drive_sync.list_backups = real_list


def main():
    test_list_json()
    test_list_json_empty()
    print("all drive_sync list checks passed")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
