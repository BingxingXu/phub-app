#!/usr/bin/env bash
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
python3 "$here/../distribution/review.py" generate
helper="${1:?staging app path}/Contents/Helpers/PHub Godot.app"
identity=${PHUB_SIGN_IDENTITY:--}
archive=${PHUB_GODOT_MAC_ZIP:-$here/out/macos.zip}
python3 "$here/build.py" "$helper" "$archive"
bridge_hash=$(shasum -a 256 "$here/PhubGame.gd" | cut -d' ' -f1)
xcrun clang++ -DPHUB_BRIDGE_SHA=\"$bridge_hash\" -std=c++17 -fobjc-arc -O2 -framework Cocoa -framework CoreGraphics "$here/Runner.mm" -o "$helper/Contents/MacOS/PHubGodot"
for engine in "$helper"/Contents/Helpers/*.app; do
  codesign --force --sign "$identity" --entitlements "$here/../inherit.plist" "$engine"
done
codesign --force --sign "$identity" --entitlements "$here/../inherit.plist" "$helper"
codesign --verify --deep --strict "$helper"
