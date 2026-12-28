#!/usr/bin/env bash
# Produce an archive for an arm64 API 29+ device. Run after tools/android.sh.
set -euo pipefail
fixture=$(cd "${1:?Expected external Stars smoke fixture directory}" && pwd -P)
cd "$(dirname "$0")/.."
if [[ $(uname -s) == Linux ]]; then
  export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
fi
source tools/env.sh
stage=$(mktemp -d out/smoke.XXXXXX)
trap 'rm -rf "$stage"' EXIT
assets=out/android/assets/phaser-runtime
mkdir -p "$stage"/{out/engine,fixture/{a,b,assets}}
cp "$assets"/{environment.js,adapter.js,host.js,phaser.min.js} "$stage/out/engine/"
cp -R "$fixture" "$stage/stars"
cp "$fixture/assets/star.png" "$stage/fixture/a/p.png"
cp "$fixture/assets/saucer.png" "$stage/fixture/b/p.png"
cp "$fixture/assets/chime.wav" "$stage/fixture/assets/"
cp "$fixture/assets/chime.wav" "$stage/fixture/b/ring.wav"
# Use the API 29 executable startup objects for Bionic TLS alignment. Only
# link libc++ statically, leaving the system C library to the device.
libs="$tools/../sysroot/usr/lib/aarch64-linux-android"
"$tools/aarch64-linux-android29-clang" -O2 -Iinclude -Wall -Werror \
  tests/{smoke,resources,limits}.c out/android-arm64/libphub_phaser.a \
  "$libs"/{libc++_static,libc++abi}.a -lGLESv3 -lEGL -llog -landroid -lm -ldl \
  -Wl,-z,max-page-size=16384 -Wl,--gc-sections -Wl,-s -o "$stage/smoke"
tar -C "$stage" -czf out/android-smoke.tar.gz .
