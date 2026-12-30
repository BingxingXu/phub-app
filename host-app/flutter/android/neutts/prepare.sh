#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
out="$PWD/build/neutts"
revision=dfd1c3c88297c190f69ca6b7f7b3431373a211fa
src="${PHUB_NEUTTS_SOURCE:-$out/source}"
sdk="$src/runtime/dist/android"
if [[ ! -e "$src/.git" ]]; then
  git init -q "$src"
  git -C "$src" fetch --depth 1 https://github.com/neuphonic/neutts.git "$revision"
  git -C "$src" checkout --detach FETCH_HEAD
fi
test "$(git -C "$src" rev-parse HEAD)" = "$revision"
git -C "$src" submodule update --init --depth 1
if [[ ! -s "$sdk/neutts.aar" ]]; then
  export ANDROID_NDK="${PHUB_NEUTTS_NDK:-$ANDROID_HOME/ndk/28.2.13676358}"
  export PATH="$ANDROID_HOME/cmake/3.22.1/bin:$PATH"
  NEUTTS_TELEMETRY_URL='' bash "$src/runtime/scripts/build_android.sh"
fi
assets="$out/assets/tts/neutts"
mkdir -p "$assets" "$out/assets/licenses/neutts" "$out/jniLibs/arm64-v8a" "$out/include"
cp "$sdk/include/neutts.h" "$out/include/"
cp "$sdk/libs/arm64-v8a/libneutts.so" "$out/jniLibs/arm64-v8a/"
cp -R "$sdk/neutts-data" "$assets/"
cp "$src/neutts/voices/lin.mtv" "$assets/"
cp -R "$sdk/LICENSE" "$sdk/THIRD_PARTY_NOTICES.md" "$sdk/licenses" "$src/neutts/voices/VOICES.md" "$out/assets/licenses/neutts/"
