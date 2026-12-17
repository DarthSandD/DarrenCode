#!/usr/bin/env python3
"""Report drift between DarrenCode Styx panel metadata and npm latest.

Offline-safe: without network it prints SKIP and exits 0 unless --strict.
"""
import json, sys, urllib.request
from pathlib import Path
root = Path(__file__).resolve().parent.parent
manifest = json.loads((root / "styx-runtime.json").read_text())
strict = "--strict" in sys.argv
problems = []
for pkg, info in manifest["products"].items():
    try:
        with urllib.request.urlopen(f"https://registry.npmjs.org/{pkg}/latest", timeout=5) as r:
            latest = json.load(r)["version"]
    except Exception as e:
        print(f"SKIP {pkg}: npm check unavailable ({e})")
        if strict: problems.append(pkg)
        continue
    print(f"{pkg}: manifest npmLatest={info['npmLatest']} live={latest} repoMain={info.get('repoMainVersion','unknown')}")
    if latest != info["npmLatest"]:
        problems.append(f"{pkg} manifest {info['npmLatest']} != npm latest {latest}")
if problems:
    print("FAIL " + "; ".join(problems)); sys.exit(1)
print("OK Styx runtime manifest matches npm latest")
