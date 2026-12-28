#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p ../../build
stage=$(mktemp -d ../../build/WebSmoke.XXXXXX)
trap 'rm -rf "$stage"' EXIT
export PHUB_WEB_TEST_DIR="$(cd "$stage" && pwd)"
mkdir -p "$stage/Probe.app/Contents"
bash embed.sh "$stage/Probe.app"
helper="$stage/Probe.app/Contents/Helpers/PHub Web.app"
bin="$helper/Contents/MacOS/PHubWeb"
codesign --verify --deep --strict "$helper"
xcrun clang++ -Wall -Wextra -Werror -std=c++17 -fobjc-arc -O2 -framework Cocoa -framework WebKit -framework Security \
  -DPHUB_WEB_SMOKE PHWebSession.mm MacWebMain.mm -o "$bin"
codesign --force --sign - "$helper"
python3 - "$bin" <<'PY'
import os, subprocess, sys
for owner, expected in [('a'*64,'initial'),('a'*64,'restored'),('b'*64,'initial')]:
    with subprocess.Popen([sys.argv[1],'meow-html',owner], stdin=subprocess.PIPE,
                          stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True) as p:
        try:
            code = p.wait(timeout=12)
        except subprocess.TimeoutExpired:
            p.kill()
            code = -1
        lines = p.stdout.read()
        print(lines, flush=True)
        assert code == 0
        assert 'PHUB error' not in lines
        for event in ('bridge ready','firstScreen','storageSaved','smoke '+expected,'smoke paused',
                      'smoke resumed-navigation-denied','flushed'):
            assert 'PHUB ' + event in lines, event
PY
