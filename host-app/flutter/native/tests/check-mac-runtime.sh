#!/bin/bash
# A Foundation-only fixture copies itself as each of the four helper binaries.
# With --bundled, also open real guest windows using the local test bundle.
set -euo pipefail
cd "$(dirname "$0")/../.."
python3 native/distribution/review.py generate
out=build/runtime-check
mkdir -p "$out"
xcrun --sdk macosx swiftc -swift-version 5 -warnings-as-errors -module-cache-path "$out/cache" \
  native/distribution/{ReviewedApp,generated/Catalog}.swift macos/Runner/RuntimeManager.swift native/tests/MacRuntimeTests.swift -o "$out/MacRuntimeTests"
"$out/MacRuntimeTests"

if [[ ${1:-} == --bundled ]]; then
  app="${2:-build/PHub Desktop.app}"
  codesign --verify --deep --strict "$app"
  for binary in "$out/MacRuntimeTests" "$app"/Contents/Helpers/PHub\ *.app/Contents/MacOS/PHub*; do
    xcrun otool -L "$binary" > "$out/dependencies.txt"
    if grep -q 'FlutterMacOS.framework' "$out/dependencies.txt"; then
      echo "Unexpected Flutter dependency on $binary" >&2
      exit 1
    fi
  done
  # All production helpers inherit their parent's sandbox. Use a real signed
  # container instead of re-signing the helpers to run from a command line.
  stage=$(mktemp -d "$out/bundle.XXXXXX")
  trap 'rm -rf "$stage"' EXIT
  contents="$stage/NativeHost.app/Contents"
  mkdir -p "$contents/MacOS"
  cp "$out/MacRuntimeTests" "$contents/MacOS/NativeHost"
  ditto "$app/Contents/Helpers" "$contents/Helpers"
  plutil -create xml1 "$contents/Info.plist"
  plutil -insert CFBundleIdentifier -string com.mydeepdesign.phub.test.nativehost "$contents/Info.plist"
  plutil -insert CFBundleExecutable -string NativeHost "$contents/Info.plist"
  plutil -insert CFBundlePackageType -string APPL "$contents/Info.plist"
  /usr/libexec/PlistBuddy -c 'Add :com.apple.security.app-sandbox bool true' -c 'Add :com.apple.security.network.client bool true' "$stage/entitlements.plist"
  codesign --force --sign - --entitlements "$stage/entitlements.plist" "$stage/NativeHost.app"
  codesign --verify --deep --strict "$stage/NativeHost.app"
  "$contents/MacOS/NativeHost" --bundled | while read -r tag line; do
    if [[ "$tag" == READY_PIDS ]]; then
      /usr/sbin/lsof -n -P -a -p "$line" -d txt -Fn > "$stage/modules"
      test "$(grep -c '^p[0-9]' "$stage/modules")" = 7
      if grep -q 'FlutterMacOS.framework' "$stage/modules"; then exit 1; fi
      echo "PASS no FlutterMacOS linked or loaded in any of the seven helpers"
    else
      echo "$tag $line"
    fi
  done
fi
