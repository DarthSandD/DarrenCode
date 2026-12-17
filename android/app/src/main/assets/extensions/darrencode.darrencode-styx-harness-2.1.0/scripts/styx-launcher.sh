#!/usr/bin/env bash
# Minimal launcher reference for the Styx harness CLI.
# The harness itself is a Python package (styx-harness-ide, stdlib only)
# installed separately; this script only finds and runs it. It is a
# reference for the expected shape, not a copy of the harness source.
set -euo pipefail

if command -v styx >/dev/null 2>&1; then
    exec styx "$@"
fi

echo "Styx harness CLI (styx) is not on PATH yet." >&2
echo "Install it, then run: styx repl" >&2
echo "From a source checkout: pip install -e .  (package: styx-harness-ide)" >&2
exit 1
