#!/usr/bin/env bash
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
python3 "$here/../distribution/review.py" generate
helper="${1:?staging app path}/Contents/Helpers/PHub Godot.app"
identity=${PHUB_SIGN_IDENTITY:--}
archive=${PHUB_GODOT_MAC_ZIP:-$here/out/macos.zip}
python3 "$here/build.py" "$helper" "$archive"
frameworks="$1/Contents/Frameworks"
if [[ ! -f "$frameworks/libPHubRig.dylib" ]]; then
  runtime="$here/../../../native/rig-runtime"
  rig=${PHUB_RIG_LIB:-}
  if [[ -z $rig ]]; then
    cargo build --locked --release --manifest-path "$runtime/Cargo.toml" --target-dir "$runtime/target"
    rig="$runtime/target/release/libphub_rig_runtime.a"
  fi
  mkdir -p "$frameworks"
  bash "$runtime/agent-dylib.sh" "$rig" "$frameworks/libPHubRig.dylib"
fi
bridge_hash=$(shasum -a 256 "$here/PhubGame.gd" | cut -d' ' -f1)
xcrun clang++ -DPHUB_BRIDGE_SHA=\"$bridge_hash\" -std=c++17 -fobjc-arc -O2 -L"$frameworks" -lPHubRig -Wl,-rpath,@executable_path/../../../../Frameworks -framework Cocoa -framework CoreGraphics -framework AVFoundation "$here/Runner.mm" "$here/../lynx/PHGameAgent.mm" -o "$helper/Contents/MacOS/PHubGodot"
for engine in "$helper"/Contents/Helpers/*.app; do
  codesign --force --sign "$identity" --entitlements "$here/../inherit.plist" "$engine"
done
codesign --force --sign "$identity" --entitlements "$here/../inherit.plist" "$helper"
codesign --verify --deep --strict "$helper"
