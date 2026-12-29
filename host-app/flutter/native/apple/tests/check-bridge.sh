#!/bin/bash
# Local software rendering using the macOS Lynx SDK. No GUI or network needed.
set -euo pipefail
cd "$(dirname "$0")/../../.."
python3 native/distribution/review.py generate
sample="${PHUB_MINIAPPS_DIR:-../../../miniapps}/bililite"
mkdir -p build
out=$(mktemp -d build/bridge-test.XXXXXX)
trap 'rm -rf "$out"' EXIT
mkdir -p "$out/bililite" "$out/js"
cp -R .sdk/bundles/LynxResources.bundle "$out/"
cp .sdk/data/icudtl.dat "$out/"
cp "$sample/src/app.json" "$out/bililite/"
python3 native/apple/suffixes.py "${JAVA_HOME:?Point JAVA_HOME at OpenJDK}/lib/security/public_suffix_list.dat" "$out/public_suffix.txt"
cp -R "$sample"/{package.json,tsconfig.json,lynx.config.ts,workbench-entry.tsx,workbench-base.css,src} "$out/js/"
ln -s "$(cd "$sample/node_modules" && pwd)" "$out/js/node_modules"
cp native/apple/tests/BridgeFixture.tsx "$out/js/src/App.tsx"
(cd "$out/js" && bun run build)
xcrun clang++ -std=c++17 -O1 -fobjc-arc -DPHUB_APPLE_DIRECT_PREVIEW=1 -DPHUB_MAC_PINNED_HTTP=1 \
  -DUSE_WEAK_SUFFIX_NAPI -isystem .sdk/include -framework Cocoa -framework ImageIO -L.sdk/lib -lLynx -Wl,-rpath,@executable_path/../../.sdk/lib \
  -framework Network -framework CFNetwork -framework Security -framework AVFoundation -framework QuartzCore -framework CoreGraphics -framework AVKit -framework CoreMedia -lcurl \
  native/apple/*.mm native/lynx/*.mm native/apple/tests/BridgeFixture.mm -o "$out/BridgeFixture"
(cd "$out" && ./BridgeFixture > probe.log 2>&1) || { grep "^PHUB " "$out/probe.log" |tail -20; exit 7; }
grep '^PHUB ' "$out/probe.log" | tee "$out/markers"
grep -qx 'PHUB cover rendered' "$out/markers"
grep -qx 'PHUB firstScreen' "$out/markers"
grep -qx 'PHUB bridge ready' "$out/markers"
grep -qx 'PHUB bridge setNavigationBarColor' "$out/markers"
if grep -q '^PHUB error' "$out/markers"; then exit 1; fi
echo 'PASS Lynx public SDK support, host rejection, callback and revoke'
