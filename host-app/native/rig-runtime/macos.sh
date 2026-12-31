#!/usr/bin/env bash
# Usage: PHUB_RIG_GGUF=/path/to/optional/model bash macos.sh /path/to/staging.app
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
python3 "$here/../../flutter/native/distribution/review.py" generate
app="${1:?staged macOS app is required}/Contents"
binary="$app/Helpers/PHubRig"
libs="$app/Frameworks"
res="$app/Resources"
identity=${PHUB_SIGN_IDENTITY:--}
if [[ ${PHUB_RIG_CLOUD_ONLY:-0} == 1 ]]; then
  binary="$app/Helpers/PHubRigCloud"
  mkdir -p "$app/Helpers" "$libs"
  rig=${PHUB_RIG_LIB:-${PHUB_VIDEO_RIG_LIB:-}}
  if [[ -z $rig ]]; then
    cargo build --release --locked --manifest-path "$here/Cargo.toml" --target-dir "$here/target"
    rig="$here/target/release/libphub_rig_runtime.a"
  fi
  bash "$here/agent-dylib.sh" "$rig" "$libs/libPHubRig.dylib"
  xcrun clang++ -arch arm64 -std=c++17 -O2 -fobjc-arc -DPHUB_CLOUD_ONLY=1 \
    -framework Foundation -framework Security "$here/mac-chat.mm" "$rig" -Wl,-dead_strip -o "$binary"
  codesign --force --sign "$identity" --entitlements "$here/../../flutter/native/inherit.plist" "$binary"
  codesign --verify --strict "$binary"
  exit 0
fi
src=${LLAMA_SRC:?set LLAMA_SRC to the pinned llama.cpp source directory}
lib=${LLAMA_LIB:?set LLAMA_LIB to the built arm64 dylib directory}
rig=${PHUB_RIG_LIB:-$here/out/libphub_rig_runtime.a}
mkdir -p "$app/Helpers" "$libs" "$res"
# The host runs the bounded, synchronous coach state machine in-process.
# The helper retains remote transport, private commands and benchmarks.
bash "$here/agent-dylib.sh" "$rig" "$libs/libPHubRig.dylib"
vision=()
if [[ -f "$lib/libmtmd.dylib" ]]; then
  name=$(otool -D "$lib/libmtmd.dylib" | awk 'NR==2 {print $1}')
  [[ "$name" =~ ^@rpath/libmtmd([.][0-9]+)*[.]dylib$ ]] || { echo "Unexpected mtmd install name" >&2; exit 1; }
  cp -L "$lib/libmtmd.dylib" "$libs/${name##*/}"
  codesign --force --sign "$identity" "$libs/${name##*/}"
  vision=(-DPHUB_VISION=1 -DPHUB_LLAMA_VISION=1 -I"$src/tools/mtmd" -lmtmd -framework CoreGraphics -framework ImageIO)
  touch "$res/rig-vision-v1"
elif [[ -n ${PHUB_RIG_MMPROJ:-} || -e "$res/rig-vision-v1" ]]; then
  echo "Vision requires libmtmd from the pinned llama.cpp build" >&2
  exit 1
fi
xcrun clang++ -arch arm64 -std=c++17 -O2 -fobjc-arc -framework Foundation -framework Security \
  -I"$src/include" -I"$src/ggml/include" "$here/mac-chat.mm" "$rig" \
  -L"$lib" ${vision[@]+"${vision[@]}"} -lllama -lggml -lggml-base -Wl,-dead_strip,-rpath,@executable_path/../Frameworks -o "$binary"
# Rust loads this function table from Contents/Frameworks. Link against
# the same pinned llama.cpp and optional mtmd binaries as the game helper.
api="$libs/libPHubLlama.dylib"
printf '#include "llama_api.h"\n' | xcrun clang++ -arch arm64 -std=c++17 -O2 -dynamiclib \
  -I"$here" -I"$src/include" -I"$src/ggml/include" -x c++ - \
  -L"$lib" ${vision[@]+"${vision[@]}"} -lllama -lggml -lggml-base \
  -install_name @rpath/libPHubLlama.dylib -Wl,-dead_strip,-rpath,@loader_path \
  -Wl,-u,_phub_llama_v2,-exported_symbol,_phub_llama_v2 -o "$api"
xcrun nm -gU "$api" | grep -E ' _phub_llama_v2$'
codesign --force --sign "$identity" "$api"
codesign --verify --strict "$api"
for name in llama ggml ggml-base ggml-blas ggml-cpu; do
  dylib=lib$name.1.dylib
  cp -L "$lib/$dylib" "$libs/$dylib"
  codesign --force --sign "$identity" "$libs/$dylib"
done
if [[ -n ${PHUB_RIG_GGUF:-} ]]; then
  cp "$PHUB_RIG_GGUF" "$res/rig-qw08.gguf"
  test "$(shasum -a 256 "$res/rig-qw08.gguf" | cut -d' ' -f1)" = bd258782e35f7f458f8aced1adc053e6e92e89bc735ba3be89d38a06121dc517
fi
if [[ -n ${PHUB_RIG_MMPROJ:-} ]]; then
  cp "$PHUB_RIG_MMPROJ" "$res/rig-qw08-mmproj.gguf"
  test "$(shasum -a 256 "$res/rig-qw08-mmproj.gguf" | cut -d' ' -f1)" = 56e4c6cfe73b0c82e3e82bc518d7591997e61d81f723fc41a586f4fa69ea2453
fi
codesign --force --sign "$identity" --entitlements "$here/../../flutter/native/inherit.plist" "$binary"
codesign --verify --strict "$binary"
