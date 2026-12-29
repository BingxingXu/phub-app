#!/bin/bash
# Exercise a reviewed profile in isolation, including the otherwise empty
# PH_EMBED_PHASER build. No network, app signing or device is required.
set -euo pipefail
cd "$(dirname "$0")/../.."
unset PHUB_DISTRIBUTION_DIR
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT
mkdir -p "$out"/{native/distribution/generated,ios/Runner,probe}
cp -R native/{phaser,shared,web,apple} "$out/native/"
cp ios/Runner/PHGameViewController.{mm,h} "$out/ios/Runner/"
python3 -B - "$out" <<'PY'
import hashlib, sys
from pathlib import Path
sys.path.insert(0,'native/distribution')
import review
out = Path(sys.argv[1])
html = b'<!doctype html><title>Test</title>'
(out/'probe/index.html').write_bytes(html)
rows = [dict(id='probe',title='Probe',engine='Web',bridge='ready',bundle=hashlib.sha256(html).hexdigest()),
        dict(id='game',title='Game',engine='Phaser',bridge='snapshot',bundle='a'*64,
             viewport=dict(width=320,height=180),audio=[])]
for name,data in review.generated(rows):
    (out/'native/distribution/generated'/name.name).write_text(data)
PY
flags=(-std=c++17 -fobjc-arc -fblocks -Wall -Wextra -Werror -I../native/phaser-runtime/include
       -I"$out/native/shared" -I"$out/native/phaser" -I"$out")
xcrun clang++ "${flags[@]}" "$out/native/phaser/AppleLanTests.mm" -framework Cocoa -o "$out/lan"
"$out/lan"
xcrun clang++ "${flags[@]}" "$out/native/web/PolicyTests.mm" -framework Cocoa -framework WebKit \
  -framework Security -o "$out/web"
"$out/web" "$out/probe/index.html"
echo '#define ENGINE_DIGEST @"compile-only"' > "$out/Trusted.h"
xcrun clang++ "${flags[@]}" -fsyntax-only "$out/native/phaser/Runner.mm" "$out/native/web/MacWebMain.mm"
if [[ ${1:-} == --ios ]]; then
  xcrun --sdk iphoneos clang++ "${flags[@]}" -target arm64-apple-ios15.0 \
    -isysroot "$(xcrun --sdk iphoneos --show-sdk-path)" -fsyntax-only \
    "$out/ios/Runner/PHGameViewController.mm" "$out/native/web/PHWebSession.mm"
  echo 'PASS iOS LAN adapters compile'
fi
