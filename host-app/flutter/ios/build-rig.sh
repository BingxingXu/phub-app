#!/bin/bash
# Isolate the Rig static archive from Phaser's separate copy of libstd.
set -euo pipefail
export IPHONEOS_DEPLOYMENT_TARGET=15.0
cd "$(dirname "$0")"
rig="${PHUB_RIG_IOS_DIR:-../../native/rig-runtime/out/ios}/libphub_rig_runtime.a"
framework="${1:?device frameworks directory required}/PHubRig.framework"
mkdir -p "$framework"
test -s "$rig" || { echo "Missing $rig" >&2; exit 1; }
vision=()
if [[ -n ${PHUB_IOS_LLAMA_LIB:-} ]]; then
  src=${LLAMA_SRC:?set LLAMA_SRC to the pinned llama.cpp source}
  # llama.cpp still exposes the decode API used by the pinned game and benchmark headers.
  vision=(-Wno-error=deprecated-declarations -DPHUB_VISION=1 -DPHUB_LLAMA_VISION=1 -Wl,-u,_phub_llama_v2,-exported_symbol,_phub_llama_v2
          -isystem "$src/include" -isystem "$src/ggml/include" -isystem "$src/tools/mtmd"
          -L"$PHUB_IOS_LLAMA_LIB" -lmtmd -lllama -lggml -lggml-cpu -lggml-base
          -framework Accelerate -framework CoreGraphics -framework ImageIO)
  for dep in "$PHUB_IOS_LLAMA_LIB"/libvendor-*.a "$PHUB_IOS_LLAMA_LIB"/libggml-blas.a; do
    if [[ -f "$dep" ]]; then vision+=("$dep"); fi
  done
fi
xcrun --sdk iphoneos clang++ -std=c++17 -target arm64-apple-ios15.0 \
  -isysroot "$(xcrun --sdk iphoneos --show-sdk-path)" -Wall -Wextra -Werror -O2 \
  -fobjc-arc -fblocks -DPHUB_RIG_IOS=1 -dynamiclib -framework Foundation -framework Security \
  -Wl,-dead_strip,-exported_symbol,_PHHasRig,-u,_phub_rig_coach,-exported_symbol,_phub_rig_coach,-u,_phub_rig_run,-exported_symbol,_phub_rig_run,-exported_symbol,_PHRunLocal,-exported_symbol,_PHRunHosted,-exported_symbol,_PHRunScore,-u,_phub_game_run,-exported_symbol,_phub_game_run,-exported_symbol,_PHBenchmark,-exported_symbol,_PHHasVision \
  -Wl,-u,_phub_model_verify,-exported_symbol,_phub_model_verify,-u,_phub_video_output,-exported_symbol,_phub_video_output,-u,_phub_task_call,-exported_symbol,_phub_task_call,-u,_phub_task_free,-exported_symbol,_phub_task_free \
  -Wl,-u,_phub_provider,-exported_symbol,_phub_provider \
  -Wl,-u,_phub_godot_init,-exported_symbol,_phub_godot_init,-u,_phub_godot_poll,-exported_symbol,_phub_godot_poll,-u,_phub_godot_command,-exported_symbol,_phub_godot_command,-u,_phub_godot_reset,-exported_symbol,_phub_godot_reset \
  -install_name @rpath/PHubRig.framework/PHubRig Runner/PHRig.mm -Xlinker -force_load -Xlinker "$rig" ${vision[@]+"${vision[@]}"} -o "$framework/PHubRig"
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
