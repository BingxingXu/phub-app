#!/bin/bash
# The embedded service inherits its parent's sandbox and cannot be run directly
# by a normal command line tool. Exercise it inside a separate signed test app.
set -euo pipefail
cd "$(dirname "$0")/../.."
host="${1:-build/PHub Desktop.app}/Contents"
mkdir -p build
stage=$(mktemp -d build/service-check.XXXXXX)
trap 'rm -rf "$stage"' EXIT
app="$stage/ServiceTests.app"
base="$app/Contents"
mkdir -p "$base/MacOS" "$base/Helpers" "$base/Resources/scoreboard"
cp "$host/Helpers/PHubService" "$base/Helpers/"
export PHUB_DISTRIBUTION_DIR="${PHUB_DISTRIBUTION_DIR:-$PWD/../../../tools/distribution}"
python3 native/distribution/review.py generate
python3 native/distribution/review.py services "$base/Resources"
cp "$host/Resources/scoreboard/service.js" "$base/Resources/scoreboard/"
cat > "$base/Info.plist" <<'PLIST'
<?xml version="1.0" encoding="UTF-8"?>
<plist version="1.0"><dict>
  <key>CFBundleIdentifier</key><string>com.mydeepdesign.phub.test.services</string>
  <key>CFBundleExecutable</key><string>ServiceTests</string>
  <key>CFBundlePackageType</key><string>APPL</string>
</dict></plist>
PLIST
sources=(native/distribution/{ReviewedApp,generated/Catalog}.swift macos/Runner/MacDevices.swift native/tests/MacServiceTests.swift)
if [[ ${PHUB_SERVICE_RIG:-0} == 1 ]]; then
  mkdir -p "$base/Frameworks"
  cp "$host/Helpers/PHubRig" "$base/Helpers/"
  cp "$host/Frameworks/"libggml*.dylib "$host/Frameworks/"libllama*.dylib "$base/Frameworks/"
  cp -c "$host/Resources/rig-qw08.gguf" "$base/Resources/" ||
    cp "$host/Resources/rig-qw08.gguf" "$base/Resources/"
  sources+=(-D MAC_SERVICE_RIG macos/Runner/MacAccount.swift macos/Runner/MacRig.swift)
fi
swiftc -module-cache-path build/ModuleCache "${sources[@]}" -o "$base/MacOS/ServiceTests"
codesign --force --sign - --entitlements macos/Runner/Release.entitlements "$app"
codesign --verify --deep --strict "$app"
"$base/MacOS/ServiceTests" "$PWD/$base/Helpers/PHubService" "$PWD/$base/Resources/scoreboard/service.js"
