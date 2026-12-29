#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT
contents="$out/Scene.app/Contents"
mkdir -p "$contents/MacOS" "$contents/Resources" "$out/native/distribution/generated"
cp -R native/web native/apple "$out/native/"
mkdir -p "$out/native"/{phaser,shared}
cp native/phaser/AppleLan.h "$out/native/phaser/"
cp native/shared/lan_room.h "$out/native/shared/"
cp native/web/Info.plist "$contents/"
bun build ../../sdk/minigame/src/android-adapter.ts --target=browser --format=iife --outfile="$out/sdk.js"
python3 -B - "$out" <<'PY'
import hashlib, json, sys
from pathlib import Path
sys.path.insert(0,'native/distribution')
import review
base = Path(sys.argv[1])
rows = []
for name, body in [('empty',''), ('color','<main style="height:100vh;background:linear-gradient(red 50%,blue 50%)"></main>'), ('scene','<main style="background:#260b52;height:35vh"></main>'),
                   ('draw','<canvas></canvas><script>document.querySelector("canvas").getContext("2d").fillRect(0,0,140,140)</script>')]:
    html = ('<!doctype html><body style="background:white;margin:0">'+body+'</body>').encode()
    folder = base/'projects'/name
    folder.mkdir(parents=True)
    (folder/'index.html').write_bytes(html)
    rows.append(dict(id=name,title=name,engine='Web',bridge='ready',bundle=hashlib.sha256(html).hexdigest()))
path = base/'desktop.json'
path.write_text(json.dumps(rows))
rows = review.load(path)
for file, data in review.generated(rows):
    (base/'native/distribution/generated'/file.name).write_text(data)
review.stage_web(rows,base/'Scene.app/Contents/Resources',base/'projects',(base/'sdk.js').read_bytes())
PY
bin="$contents/MacOS/PHubWeb"
xcrun clang++ -std=c++17 -Wall -Wextra -Werror -fobjc-arc -O2 -framework Cocoa -framework WebKit \
 -framework Security "$out/native/web/"{MacWebMain,PHWebSession}.mm -o "$bin"
codesign --force --sign - "$out/Scene.app"
python3 - "$bin" <<'PY'
import subprocess, sys, selectors
for game in ['scene','draw','color','empty']:
    with subprocess.Popen([sys.argv[1],game,'a'*64],stdin=subprocess.PIPE,stdout=subprocess.PIPE,bufsize=0) as child:
        try:
            with selectors.DefaultSelector() as events:
                events.register(child.stdout,selectors.EVENT_READ)
                lines = []
                while events.select(15):
                    line = child.stdout.readline().decode().strip()
                    if not line: break
                    lines.append(line)
                    if 'firstScreen' in line or 'error' in line: break
                expected = 'PHUB error first-screen' if game == 'empty' else 'PHUB firstScreen'
                assert 'PHUB bridge ready' in lines and lines[-1] == expected, (game,lines)
                print('PASS',game,expected)
        finally:
            child.stdin.close()
            try: child.wait(5)
            except subprocess.TimeoutExpired: child.kill()
PY
