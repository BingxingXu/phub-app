#!/bin/bash
# Isolated integration app. Only the entry component is replaced in the scratch copy.
set -euo pipefail
cd "$(dirname "$0")/../.."
work=$(mktemp -d "${TMPDIR:-/tmp}/phub-seven-test.XXXXXXXX")
trap 'rm -rf "$work"' EXIT
sample="${PHUB_MINIAPPS_DIR:-../../../miniapps}/silent-seven"
mkdir "$work/js"
cp -R "$sample"/{package.json,bun.lock,tsconfig.json,lynx.config.ts,workbench-entry.tsx,workbench-base.css,src} "$work/js/"
mode=${PHUB_SEVEN_MODE:-watch}
case "$mode" in
  watch) play=0 ;;
  play) play=1 ;;
  *) exit 64 ;;
esac
sed "s/sessionSpec('watch')/sessionSpec('$mode')/" native/tests/Seven.tsx > "$work/js/src/App.tsx"
(
  cd "$work/js"
  bun install --frozen-lockfile --ignore-scripts
  bun run typecheck
  bun run build
  test -s dist/main.lynx.bundle
)
if [[ ${1:-} == --js-only ]]; then
  echo 'PASS Silent Seven integration bundle'
  exit 0
fi
host="${1:-build/PHub Desktop.app}/Contents"
lynx="$host/Helpers/PHub Lynx.app/Contents"
app="$work/Seven.app"
base="$app/Contents"
mkdir -p "$base/MacOS" "$base/Helpers" "$base/Frameworks" "$base/Resources"
cp -R "$lynx/Resources/LynxResources.bundle" "$lynx/Resources/icudtl.dat" "$base/Resources/"
# Keep the original trusted release intact and separate from the test JS.
export PHUB_SEVEN=1 MINIAPP_OUTPUT="$work/release"
mkdir -p "$MINIAPP_OUTPUT/silent-seven/dist"
cp "$lynx/Resources/silent-seven/main.lynx.bundle" "$MINIAPP_OUTPUT/silent-seven/dist/"
bash native/seven.sh verify >/dev/null
bash native/seven.sh embed "$base/Resources"
cp "$work/js/dist/main.lynx.bundle" "$base/Resources/test.bundle"
cp "$lynx/Frameworks/libLynx.dylib" "$base/Frameworks/"
cp "$host/Frameworks/"libggml*.dylib "$host/Frameworks/"libllama*.dylib \
  "$host/Frameworks/"{libPHubRig,libPHubLlama}.dylib "$base/Frameworks/"
for library in "$host/Frameworks/"libmtmd*.dylib; do
  if [[ -f "$library" ]]; then cp "$library" "$base/Frameworks/"; fi
done
cp -c "$host/Resources/rig-qw08.gguf" "$base/Resources/" ||
  cp "$host/Resources/rig-qw08.gguf" "$base/Resources/"
cp native/Info.plist "$base/"
plutil -replace CFBundleIdentifier -string com.mydeepdesign.phub.test.seven "$base/Info.plist"
xcrun clang++ -std=c++17 -fobjc-arc -O1 -DPHUB_APPLE_DIRECT_PREVIEW=0 -DUSE_WEAK_SUFFIX_NAPI \
  -DPHUB_TABLES=1 -DPHUB_TEST_PLAY="$play" \
  -isystem .sdk/include -framework Cocoa -L.sdk/lib -lLynx -Wl,-rpath,@executable_path/../Frameworks \
  -framework Network -framework CFNetwork -framework Security -framework AVFoundation -framework QuartzCore -framework AVKit -framework CoreMedia \
  native/apple/*.mm native/lynx/*.mm native/tests/Seven.mm -o "$base/MacOS/PHubLynx"
codesign --force --sign - --entitlements macos/Runner/Release.entitlements "$app"
codesign --verify --deep --strict "$app"
"$base/MacOS/PHubLynx" > "$work/log" 2>&1 || { grep '^PHUB ' "$work/log" | tail -20; exit 1; }
grep '^PHUB ' "$work/log"
grep -qx 'PHUB seven complete' "$work/log"
! grep -q '^PHUB error' "$work/log" || exit 1
echo "PASS signed Silent Seven $mode, pause, recovery, nine commits, sealed vote and finish"
