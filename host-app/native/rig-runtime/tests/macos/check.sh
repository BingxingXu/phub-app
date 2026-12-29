#!/usr/bin/env bash
# Build and exercise the actual Swift boundary inside an isolated, signed sandbox.
set -euo pipefail
cd "$(dirname "$0")/../.."
if [[ ${1:-} == --cloud-only ]]; then
  export PHUB_RIG_CLOUD_ONLY=1
else
  : "${PHUB_RIG_GGUF:?the local smoke test requires PHUB_RIG_GGUF}"
fi
mkdir -p out
work=$(mktemp -d out/rig-check.XXXXXX)
trap 'rm -rf "$work"' EXIT
stage="$work/MacRigCheck.app"
mkdir -p "$stage/Contents/MacOS"
cat > "$stage/Contents/Info.plist" <<'PLIST'
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
<key>CFBundleIdentifier</key><string>com.mydeepdesign.phub.rigtests</string>
<key>CFBundleExecutable</key><string>check</string>
<key>CFBundlePackageType</key><string>APPL</string>
</dict></plist>
PLIST
bash macos.sh "$stage"
runner=../../flutter/macos/Runner
python3 ../../flutter/native/distribution/review.py generate
xcrun swiftc -swift-version 5 -module-cache-path out/modules \
  ../../flutter/native/distribution/{ReviewedApp,generated/Catalog}.swift "$runner/MacAccount.swift" "$runner/MacRig.swift" tests/macos/Frames.swift tests/macos/main.swift -o "$stage/Contents/MacOS/check"
codesign --force --sign "${PHUB_SIGN_IDENTITY:--}" --entitlements "$runner/Release.entitlements" "$stage"
codesign --verify --deep --strict "$stage"
"$stage/Contents/MacOS/check" "$@"
