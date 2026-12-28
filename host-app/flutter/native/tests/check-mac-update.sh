#!/usr/bin/env bash
# Usage: bash native/tests/check-mac-update.sh <receipt> <replacement> [app]
set -euo pipefail
cd "$(dirname "$0")/../.."
app="${3:-build/PHub Desktop.app}"
codesign --verify --deep --strict "$app"
stage=$(mktemp -d build/update.XXXXXX)
trap 'rm -rf "$stage"' EXIT
contents="$stage/NativeHost.app/Contents"
mkdir -p "$contents/MacOS" "$contents/Resources"
cp "$1" "$contents/Resources/receipt"
cp "$2" "$contents/Resources/replacement"
xcrun --sdk macosx swiftc -swift-version 5 -module-cache-path build/ModuleCache \
  native/distribution/{ReviewedApp,generated/Catalog}.swift \
  macos/Runner/{MacAccount,PublicMarket,MacMarket,RuntimeManager}.swift \
  native/tests/MacUpdateTests.swift -o "$contents/MacOS/NativeHost"
helper=Lynx
if grep -q '^phub-web-v1|' "$1"; then helper=Web; fi
ditto "$app/Contents/Helpers/PHub $helper.app" "$contents/Helpers/PHub $helper.app"
plutil -create xml1 "$contents/Info.plist"
plutil -insert CFBundleIdentifier -string com.mydeepdesign.phub.test.approval "$contents/Info.plist"
plutil -insert CFBundleExecutable -string NativeHost "$contents/Info.plist"
plutil -insert CFBundlePackageType -string APPL "$contents/Info.plist"
/usr/libexec/PlistBuddy -c 'Add :com.apple.security.app-sandbox bool true' "$stage/entitlements.plist"
if [[ $helper == Web ]]; then
  /usr/libexec/PlistBuddy -c 'Add :com.apple.security.network.client bool true' "$stage/entitlements.plist"
fi
codesign --force --sign - --entitlements "$stage/entitlements.plist" "$stage/NativeHost.app"
codesign --verify --deep --strict "$stage/NativeHost.app"
"$contents/MacOS/NativeHost"
