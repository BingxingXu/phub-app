#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
python3 native/distribution/review.py generate
work=$(mktemp -d build/lynx-game.XXXXXX)
trap 'rm -rf "$work"' EXIT
host="${1:-build/PHub Desktop.app}/Contents"
sample="${PHUB_MINIAPPS_DIR:-../../../miniapps}/bililite"
mkdir "$work/js"
cp -R "$sample"/{package.json,tsconfig.json,lynx.config.ts,workbench-entry.tsx,workbench-base.css,src} "$work/js/"
ln -s "$(cd "$sample/node_modules" && pwd)" "$work/js/node_modules"
cp native/tests/LynxGame.tsx "$work/js/src/App.tsx"
(cd "$work/js" && bun run build)
app="$work/GameSDK.app"
base="$app/Contents"
mkdir -p "$base/MacOS" "$base/Helpers" "$base/Frameworks"
cp -R "$host/Helpers/PHub Lynx.app/Contents/Resources" "$base/"
cp "$work/js/dist/main.lynx.bundle" "$base/Resources/test.bundle"
cp "$host/Helpers/PHub Lynx.app/Contents/Frameworks/libLynx.dylib" "$base/Frameworks/"
cp "$host/Frameworks/"libggml*.dylib "$host/Frameworks/"libllama*.dylib \
  "$host/Frameworks/"{libPHubRig,libPHubLlama}.dylib "$base/Frameworks/"
for library in "$host/Frameworks/"libmtmd*.dylib; do
  if [[ -f "$library" ]]; then cp "$library" "$base/Frameworks/"; fi
done
cp -c "$host/Resources/rig-qw08.gguf" "$base/Resources/" ||
  cp "$host/Resources/rig-qw08.gguf" "$base/Resources/"
cp native/Info.plist "$base/"
plutil -replace CFBundleIdentifier -string com.mydeepdesign.phub.test.lynxgame "$base/Info.plist"
xcrun clang++ -std=c++17 -fobjc-arc -O1 -DPHUB_APPLE_DIRECT_PREVIEW=0 -DUSE_WEAK_SUFFIX_NAPI \
  -isystem .sdk/include -framework Cocoa -L.sdk/lib -lLynx -Wl,-rpath,@executable_path/../Frameworks \
  -framework Network -framework CFNetwork -framework Security -framework AVFoundation -framework QuartzCore -framework AVKit -framework CoreMedia \
  native/apple/*.mm native/lynx/*.mm native/tests/LynxGame.mm -o "$base/MacOS/PHubLynx"
codesign --force --sign - --entitlements macos/Runner/Release.entitlements "$app"
codesign --verify --deep --strict "$app"
"$base/MacOS/PHubLynx" > "$work/log" 2>&1 || { tail -10 "$work/log"; exit 1; }
grep '^PHUB ' "$work/log"
for method in storageGet storageSet storageInfo storageRemove storageClear agentPlay agentCompanion setNavigationBarColor; do
  grep -qx "PHUB bridge $method" "$work/log"
done
! grep -q '^PHUB error' "$work/log" || exit 1
echo 'PASS signed Lynx SDK storage, agent.play, act, seat action and release'
