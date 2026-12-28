#!/bin/bash
# Run the real Mac helper with a temporary, independently indexed game.
set -euo pipefail
cd "$(dirname "$0")/../.."
runtime=$(cd "${PHUB_PHASER_RUNTIME:-../native/phaser-runtime}" && pwd)
cmp ../native/phaser-runtime/js/host.js "$runtime/out/engine/host.js"
out=$(mktemp -d /private/tmp/phub-phaser.XXXXXXXX)
trap 'rm -rf "$out"' EXIT
export PHUB_SWITCH_FOCUS=0
flags=(-std=c++17 -fobjc-arc)
if [[ ${1:-} == --switch-focus ]]; then
  export PHUB_SWITCH_FOCUS=1
  flags+=(-include "$PWD/native/tests/PhaserFocusProbe.h")
fi
root="$out/repo/host-app/flutter"
mkdir -p "$root/native" "$out/tools/distribution" "$root/build" "$root/../native"
export PHUB_DISTRIBUTION_DIR="$out/tools/distribution"
cp -R native/{distribution,phaser,shared} "$root/native/"
ln -s "$runtime" "$root/../native/phaser-runtime"
cd "$root"
export PHUB_PHASER_PACKAGES="$out/games"
export PHUB_EXPECT_BACKGROUND=0
if [[ ${1:-} == --expect-background ]]; then export PHUB_EXPECT_BACKGROUND=1; fi
python3 -B - "$out" <<'PY'
import json, hashlib, sys, os
from pathlib import Path
sys.path.insert(0,'native/distribution')
from phaser_packages import index
out = Path(sys.argv[1])
game = out/'games/probe'
game.mkdir(parents=True)
(game/'game.js').write_text("""
const canvas = document.createElement('canvas');
canvas.width = 320;
canvas.height = 180;
const ctx = canvas.getContext('2d');
function draw() {
  ctx.fillStyle='#377ab2';
  ctx.fillRect(0,0,160,180);
  __phPresent(canvas);
}
phub.game.ready();
if (SWITCH_FOCUS) {
  draw();
  phub.agent.setRecentProgress({percent:11}).catch(e => {
    if (e.code === 'closed') {
      phub.agent.setRecentProgress({percent:47}).then(() => phub.agent.setRecentProgress({clear:true}));
    }
  });
} else if (EXPECT_BACKGROUND) {
  // A non-empty first frame proves that the rejected request reached JS.
  phub.agent.setRecentProgress({percent:47}).catch(e => { if (e.code === 'closed') draw(); });
} else {
  draw();
  phub.agent.setRecentProgress({percent:47}).then(() => phub.agent.setRecentProgress({clear:true}));
}
""".replace("SWITCH_FOCUS",os.environ["PHUB_SWITCH_FOCUS"]).replace("EXPECT_BACKGROUND",os.environ['PHUB_EXPECT_BACKGROUND']))
data = index(game)
digest = hashlib.sha256(data).hexdigest()
game.with_suffix('.index.json').write_bytes(data)
game.with_suffix('.sha256').write_text(digest)
profile = dict(id='probe', title='Progress test', engine='Phaser', bridge='snapshot',
               bundle=digest, viewport=dict(width=320,height=180), audio=[])
(out/'tools/distribution/desktop.json').write_text(json.dumps([profile]))
PY
python3 -B native/distribution/review.py generate
python3 -B native/phaser/fixture.py --engine
app="$out/Game.app/Contents"
mkdir -p "$app/MacOS"
cp native/phaser/Info.plist "$app/"
mv build/phaser-resources "$app/Resources"
bin="$app/MacOS/PHubPhaser"
xcrun clang++ "${flags[@]}" -I"$runtime/include" -Ibuild native/phaser/Runner.mm \
  "$runtime/out/macos-arm64/libphub_phaser.a" -framework Cocoa -framework AVFoundation \
  -framework IOSurface -framework CoreText -framework CoreGraphics -framework CoreFoundation \
  -framework CoreServices -framework Metal -framework QuartzCore -framework OpenGL -o "$bin"
codesign --force --sign - "$out/Game.app"
python3 - "$bin" <<'PY'
import os, subprocess, sys, time
from pathlib import Path
background = os.environ['PHUB_EXPECT_BACKGROUND'] == '1'
app = Path(sys.argv[1]).parents[2]
pipe, log = app.parent/'input', app.parent/'output'
os.mkfifo(pipe)
log.touch()
fd = os.open(pipe,os.O_RDWR)
try:
    with subprocess.Popen(["open","-n","-W","--stdin",pipe,"--stdout",log,app,"--args","probe"]) as child:
        try:
            until = time.monotonic()+8
            while time.monotonic()<until and child.poll() is None:
                text = log.read_text()
                if 'PHUB firstScreen' in text and (background or 'PHUB progress c' in text): break
                time.sleep(0.1)
            os.write(fd,b"close\n")
            child.wait(timeout=5)
        finally:
            if child.poll() is None: child.kill()
finally:
    os.close(fd)
lines = log.read_text().splitlines()
print(lines)
assert child.returncode == 0 and 'PHUB firstScreen' in lines
assert lines.count('PHUB bridge snapshot') == 1
assert lines.count('PHUB focus round trip') == int(os.environ['PHUB_SWITCH_FOCUS'])
assert [x for x in lines if x.startswith('PHUB progress ')] == ([] if background else ['PHUB progress p47','PHUB progress c'])
PY
