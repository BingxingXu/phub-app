#!/usr/bin/env bash
# The Android host carries the engine only. Games arrive via distribution.
set -euo pipefail
if [[ $# != 0 ]]; then
  echo "Usage: $0 (no game package)" >&2
  exit 2
fi
cd "$(dirname "$0")/.."
mkdir -p out
tmp=$(mktemp -d out/.android.XXXXXX)
trap 'rm -rf "$tmp"' EXIT
stage="$tmp/new"
assets="$stage/assets/phaser-runtime"
libs="$stage/jniLibs/arm64-v8a"
mkdir -p "$assets" "$libs"

if [[ $(uname -s) == Linux ]]; then
  export ANDROID_HOME="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
fi
source tools/env.sh
bash tools/build.sh android-arm64
cp out/engine/{environment.js,phaser.min.js,adapter.js,host.js,LICENSE*} "$assets/"
"$CXX_aarch64_linux_android" -std=c++17 -O2 -fPIC -fvisibility=hidden -Wall -Werror \
  -shared -static-libstdc++ -Iinclude -Wl,-soname,libphub_phaser.so -Wl,-z,max-page-size=16384 \
  -Wl,--exclude-libs,ALL -Wl,--no-undefined -Wl,--gc-sections -Wl,-s \
  android/jni.cpp out/android-arm64/libphub_phaser.a -lGLESv3 -lEGL -llog -landroid -lm -ldl \
  -o "$libs/libphub_phaser.so"

# Replace as a unit, leaving the previous build intact if verification or linking fails.
if [[ -d out/android ]]; then
  mv out/android "$tmp/previous"
fi
mv "$stage" out/android
echo "Android arm64-v8a Phaser assets and library ready in $PWD/out/android"
