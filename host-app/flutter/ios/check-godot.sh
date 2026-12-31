#!/bin/bash
# Device link, market gate, and an optional native desktop engine test.
# No simulator, signing credentials, or device required.
set -euo pipefail
cd -P "$(dirname "$0")"
export PHUB_IOS_GODOT_NATIVE=1 CODE_SIGNING_ALLOWED=NO
export PHUB_DISTRIBUTION_DIR="${PHUB_DISTRIBUTION_DIR:-$(cd ../../../../tools/distribution && pwd -P)}"
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT
mkdir -p "$out/ios/Runner" "$out/native/lynx" "$out/native/distribution/generated" "$out/app"
python3 -B - "$out" <<'PY'
import sys
from pathlib import Path
sys.path.insert(0, '../native/distribution')
from review import load, default_review, generated
for p, data in generated(load(default_review())):
    if p.name in ('Catalog.swift', 'Engines.h', 'profiles.inc'):
        (Path(sys.argv[1]) / 'native/distribution/generated' / p.name).write_text(data)
PY
export CPATH="$out/ios/Runner:$out/native/lynx${CPATH:+:$CPATH}"
python3 -B stage-orbit.py "$out/app"
bash build-godot.sh "$out/app/Frameworks"
bash build-rig.sh "$out/app/Frameworks"
for framework in PHubRig PHubGodot; do
  binary="$out/app/Frameworks/$framework.framework/$framework"
  xcrun lipo "$binary" -verify_arch arm64
  xcrun vtool -show-build "$binary" | grep -E 'platform IOS$'
  xcrun nm -gU "$binary" >>"$out/symbols"
done
for symbol in PHGodotV1 phub_godot_init phub_godot_poll phub_godot_command phub_godot_reset phub_task_call phub_task_free phub_model_verify phub_video_output phub_provider; do
  grep -E " _$symbol$" "$out/symbols"
done
sdk=$(xcrun --sdk iphoneos --show-sdk-path)
for source in Runner/PHOrbitController.mm ../native/lynx/PHGameAgent.mm; do
  xcrun --sdk iphoneos clang++ -std=c++17 -target arm64-apple-ios15.0 -isysroot "$sdk" \
    -Wall -Wextra -Werror -fobjc-arc -fblocks -c "$source" -o "$out/$(basename "$source" .mm).o"
done
sources=(../native/distribution/ReviewedApp.swift "$out/native/distribution/generated/Catalog.swift" \
         Runner/DeviceMarket.swift GodotProbeTests/CompatibilityTests.swift)
xcrun --sdk iphoneos swiftc -target arm64-apple-ios15.0 -sdk "$sdk" -module-cache-path "$out/ios-cache" \
  -parse-as-library "${sources[@]}" "$out/PHOrbitController.o" "$out/PHGameAgent.o" \
  -F"$out/app/Frameworks" -framework PHubRig -framework UIKit -framework CoreGraphics -framework QuartzCore \
  -framework AVFoundation -framework Security -lc++ -Xlinker -rpath -Xlinker @executable_path/Frameworks \
  -o "$out/gate"
xcrun vtool -show-build "$out/gate" | grep -E 'platform IOS$'
xcrun --sdk macosx swiftc -module-cache-path "$out/mac-cache" -parse-as-library "${sources[@]}" -o "$out/test"
"$out/test" "$out/app"

if [[ ${PHUB_GODOT_DESKTOP_TEST:-0} == 1 ]]; then
  python3 -B stage-orbit.py --desktop "$out"
  rig="${PHUB_RIG_MAC_DIR:-../../native/rig-runtime/out}/libphub_rig_runtime.a"
  xcrun --sdk macosx clang++ -std=c++17 -Wall -Wextra -Werror -I"$out" -IGodotNative \
    -Wl,-rpath,"$out",-dead_strip -L"$out" -lgodotkit -framework Foundation -framework Security \
    -framework SystemConfiguration GodotProbeTests/Instance.cpp "$rig" -o "$out/instance"
  HOME="$out" "$out/instance" --headless --main-pack "$out"/app/PHubApps/*/*.pck \
    --script "$out/app/PHubOrbit/Orbit.gd" --disable-crash-handler >"$out/log" || { cat "$out/log"; exit 1; }
  python3 - "$out/log" <<'PY'
import json, sys
lines = open(sys.argv[1]).read().splitlines()
def select(prefix):
    return [json.loads(line[len(prefix):]) for line in lines if line.startswith(prefix)]
assert lines.count('PHUB_ENGINE 4.7.3') == 1, lines
states = select('PHUB_PUBLISH ')
assert [(s['seq'], s['paused']) for s in states] == [(1, False), (2, True), (3, False)] * 3, lines
assert [m['op'] for m in select('PHUB_AGENT ')] == ['init','updateContext','updateContext'] * 3, lines
assert select('PHUB_RECEIPT ').count({'id':1,'status':'ok'}) == 3, lines
print('libgodot 4.7.3 + Rust GDExtension: 3 native load/pause/resume/close cycles passed')
PY
fi
