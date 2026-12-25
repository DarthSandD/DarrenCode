#!/usr/bin/env python3
"""Verify every fetch URL pinned in wheelhouse.json resolves.

Fetch URLs are each package's `url` plus notices URLs: what
build-wheelhouse.py and pip actually download. `built-from` header URLs are
historical build provenance (Termux pool rotates them) and are not fetched,
so they are excluded. Exit 1 listing dead URLs. Run before calling a build
stable: pip on device depends on these assets existing.
"""
import json, re, sys, urllib.request

manifest = json.load(open("wheelhouse.json"))
urls = []
for package in manifest["packages"]:
    urls.append(package["url"])
    notices = package.get("notices")
    if notices:
        urls.append(notices["url"])
# The wheels page is what pip on device reads; its release-asset links must
# resolve too, not just the provenance URLs above.
page = open(f"docs/site/wheels/{manifest['python-version']}/wheels.html").read()
urls += [u.split("#")[0] for u in re.findall(r'href="(https://[^"]+)"', page)]

dead = []
for u in urls:
    req = urllib.request.Request(u, method="HEAD", headers={"User-Agent": "darrencode-check"})
    try:
        with urllib.request.urlopen(req, timeout=20) as r:
            print(r.status, u)
    except Exception as e:
        print("DEAD", e, u)
        dead.append(u)
print(f"{len(urls) - len(dead)}/{len(urls)} wheelhouse fetch URLs live")
sys.exit(1 if dead else 0)
