#!/usr/bin/env python3
"""Verify every URL pinned in wheelhouse.json resolves (HEAD, follows redirects).
Exit 1 listing dead URLs. Run before calling a build stable: pip on device
depends on these assets existing."""
import json, sys, urllib.request, urllib.error
urls = []
def walk(x):
    if isinstance(x, dict):
        for k, v in x.items():
            if k == "url" and isinstance(v, str): urls.append(v)
            else: walk(v)
    elif isinstance(x, list):
        for i in x: walk(i)
walk(json.load(open("wheelhouse.json")))
dead = []
for u in urls:
    req = urllib.request.Request(u, method="HEAD", headers={"User-Agent": "darrencode-check"})
    try:
        with urllib.request.urlopen(req, timeout=20) as r: print(r.status, u)
    except Exception as e:
        print("DEAD", e, u); dead.append(u)
sys.exit(1 if dead else 0)
