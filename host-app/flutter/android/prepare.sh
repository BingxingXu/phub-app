#!/usr/bin/env bash
# Prepare external dependencies before opening the project in Android Studio.
set -euo pipefail
cd "$(dirname "$0")"
npm ci --ignore-scripts --no-audit --no-fund --legacy-peer-deps
python3 tools/prepare-sparkling.py
bash ../../native/service-runtime/fetch-quickjs.sh
aidl="$PWD/service-runtime/src/main/aidl/com/mydeepdesign/phub/service"
res="$PWD/app/src/main/res"
mkdir -p "$aidl" "$res"
cp ../../native/service-runtime/aidl/*.aidl "$aidl/"
cp -R ../../debug-verifier-overlay/res/. "$res/"
node ../../package-host-design.mjs "$res"
assets="$PWD/app/src/main/assets"
python3 ../../prepare-sherpa.py "$PWD/app" "$assets"
python3 tinymix/prepare.py
bash neutts/prepare.sh
bash avatar/prepare.sh
ANDROID_NDK_HOME="$ANDROID_HOME/ndk/27.0.12077973" bash ../../plugins/phub_media/native/prepare.sh android .gradle/phub-mp4
mkdir -p "$assets/licenses"
cp .gradle/phub-mp4/FFmpeg-LGPL-2.1.txt "$assets/licenses/"
if [[ ${PHUB_REUSE_LLAMA:-} == true ]]; then
  so=app/src/main/jniLibs/arm64-v8a/libphub_llm.so
  test -s "$so"
  test -s app/src/main/assets/licenses/llama.cpp.txt
  # Pre-FFI builds only export the JNI methods used by the game runtime.
  if ! "$ANDROID_HOME"/ndk/27.0.12077973/toolchains/llvm/prebuilt/*/bin/llvm-nm -D --defined-only "$so" |
      grep -E ' T phub_llama_v2$' >/dev/null; then
    echo "Rebuilding llama.cpp for Rust role chat (missing phub_llama_v2)" >&2
    bash build-llama.sh
  fi
else
  bash build-llama.sh
fi
