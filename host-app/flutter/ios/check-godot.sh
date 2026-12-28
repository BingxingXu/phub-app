#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
out=.generated/godot
mkdir -p "$out"
files=(GodotProbe/GodotProbe.swift GodotProbeTests/CompatibilityTests.swift)
xcrun --sdk iphoneos swiftc -sdk "$(xcrun --sdk iphoneos --show-sdk-path)" -target arm64-apple-ios17.0 \
  -module-cache-path "$out/ios-cache" -parse-as-library "${files[@]}" -o "$out/GodotProbe"
xcrun vtool -show-build "$out/GodotProbe" | grep 'platform IOS'
xcrun --sdk macosx swiftc -module-cache-path "$out/mac-cache" -parse-as-library "${files[@]}" -o "$out/GodotProbeTests"
"$out/GodotProbeTests" "${1:?pass the original offline orbit-tap.pck}"
