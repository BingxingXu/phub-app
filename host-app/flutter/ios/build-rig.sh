#!/bin/bash
# Isolate the Rig static archive from Phaser's separate copy of libstd.
set -euo pipefail
cd "$(dirname "$0")"
rig="${PHUB_RIG_IOS_DIR:-../../native/rig-runtime/out/ios}/libphub_rig_runtime.a"
framework="${1:?device frameworks directory required}/PHubRig.framework"
mkdir -p "$framework"
test -s "$rig" || { echo "Missing $rig" >&2; exit 1; }
vision=()
if [[ -n ${PHUB_IOS_LLAMA_LIB:-} ]]; then
  src=${LLAMA_SRC:?set LLAMA_SRC to the pinned llama.cpp source}
  vision=(-DPHUB_VISION=1 -isystem "$src/include" -isystem "$src/ggml/include" -isystem "$src/tools/mtmd"
          -L"$PHUB_IOS_LLAMA_LIB" -lmtmd -lllama -lggml -lggml-cpu -lggml-base
          -framework Accelerate -framework CoreGraphics -framework ImageIO)
  for dep in "$PHUB_IOS_LLAMA_LIB"/libvendor-*.a "$PHUB_IOS_LLAMA_LIB"/libggml-blas.a; do
    if [[ -f "$dep" ]]; then vision+=("$dep"); fi
  done
fi
xcrun --sdk iphoneos clang++ -std=c++17 -target arm64-apple-ios15.0 \
  -isysroot "$(xcrun --sdk iphoneos --show-sdk-path)" -Wall -Wextra -Werror -O2 \
  -fobjc-arc -fblocks -DPHUB_RIG_IOS=1 -dynamiclib -framework Foundation -framework Security \
  -Wl,-dead_strip,-exported_symbol,_PHHasRig,-u,_phub_rig_coach,-exported_symbol,_phub_rig_coach,-u,_phub_rig_run,-exported_symbol,_phub_rig_run,-exported_symbol,_PHRunLocal,-exported_symbol,_PHRunHosted,-exported_symbol,_PHRunScore,-exported_symbol,_PHRunGame,-exported_symbol,_PHBenchmark,-exported_symbol,_PHHasVision,-exported_symbol,_PHQwen \
  -install_name @rpath/PHubRig.framework/PHubRig Runner/PHRig.mm "$rig" ${vision[@]+"${vision[@]}"} -o "$framework/PHubRig"
cat > "$framework/Info.plist" <<'PLIST'
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
<key>CFBundleIdentifier</key><string>com.mydeepdesign.phub.rig</string>
<key>CFBundleExecutable</key><string>PHubRig</string>
<key>CFBundleName</key><string>PHubRig</string>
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
