#!/bin/bash
# Build the signed device runtime offline. Only the arm64 iPhoneOS slice is used.
set -euo pipefail
cd "$(dirname "$0")"
framework="${1:?device frameworks directory required}/PHubGodot.framework"
temp=$(mktemp -d)
trap 'rm -rf "$temp"' EXIT
python3 -B stage-orbit.py --extract "$temp"
mkdir -p "$framework"
xcrun --sdk iphoneos clang++ -std=c++17 -target arm64-apple-ios15.0 \
  -isysroot "$(xcrun --sdk iphoneos --show-sdk-path)" -Wall -Wextra -Werror -O2 \
  -fobjc-arc -fblocks -dynamiclib -I"$temp" -framework Foundation -framework Security \
  -framework Metal -framework UIKit -framework QuartzCore -framework CoreGraphics \
  -framework OpenGLES -framework GameController -framework CoreMotion -framework AudioToolbox \
  -framework AVFoundation -framework CoreAudio -framework CoreMIDI -framework CoreText \
  -framework CoreVideo -framework SystemConfiguration -lz \
  -Wl,-dead_strip,-exported_symbol,_PHGodotV1 \
  -install_name @rpath/PHubGodot.framework/PHubGodot GodotNative/Runtime.mm "$temp/libgodotkit.a" \
  -o "$framework/PHubGodot"
cat > "$framework/Info.plist" <<'PLIST'
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
<key>CFBundleIdentifier</key><string>com.mydeepdesign.phub.godot</string>
<key>CFBundleExecutable</key><string>PHubGodot</string>
<key>CFBundleName</key><string>PHubGodot</string>
<key>CFBundleShortVersionString</key><string>1.0</string>
<key>CFBundleVersion</key><string>1</string>
<key>CFBundlePackageType</key><string>FMWK</string>
<key>CFBundleSupportedPlatforms</key><array><string>iPhoneOS</string></array>
<key>MinimumOSVersion</key><string>15.0</string>
</dict></plist>
PLIST
if [[ -n "${EXPANDED_CODE_SIGN_IDENTITY:-}" && "${CODE_SIGNING_ALLOWED:-YES}" == YES ]]; then
  codesign --force --sign "$EXPANDED_CODE_SIGN_IDENTITY" "$framework"
fi
