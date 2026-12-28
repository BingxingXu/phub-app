#!/usr/bin/env bash
set -euo pipefail
mode=${1:-}
case "$mode" in
  macos-arm64|android-arm64) platform=$mode ;;
  test) platform=macos-arm64
        package="$(cd "${2:?missing verified package directory}" && pwd)" ;;
  *) echo "Usage: $0 macos-arm64|android-arm64|test PACKAGE" >&2; exit 2 ;;
esac
cd "$(dirname "$0")/.."
out="out/$platform"
mkdir -p "$out"

if [[ $platform == android-arm64 ]]; then
  source tools/env.sh
  cc=$CC_aarch64_linux_android
  rust=target/android/aarch64-linux-android/release
  options=(--target-dir target/android --target aarch64-linux-android)
else
  export MACOSX_DEPLOYMENT_TARGET=11.0
  cc=clang
  rust=target/release
  options=(--target-dir target)
fi
python3 tools/prepare.py
cargo build --release --locked "${options[@]}"
rm -f out/engine/LICENSE-Skia
for license in "$rust"/build/skia-bindings/*/out/skia/LICENSE_SKIA \
               "$rust"/build/skia-bindings-*/out/skia/LICENSE_SKIA; do
  if [[ -f "$license" && -s "$license" ]]; then
    cp "$license" out/engine/LICENSE-Skia
    break
  fi
done
flags=(-O2 -fPIC -fvisibility=hidden -fwrapv -fno-strict-aliasing -Ideps/quickjs -Iinclude)
if [[ $platform == android-arm64 ]]; then
  flags+=(-DPH_WEBGL)
  cat js/webgl.js js/environment.js > out/engine/environment.js
fi
objects=()
for src in quickjs libregexp libunicode dtoa cutils; do
  obj="$out/$src.o"
  if [[ ! -f "$obj" || "$obj" -ot tools/build.sh || "$obj" -ot deps/quickjs/$src.c ]]; then
    "$cc" "${flags[@]}" -D_GNU_SOURCE -DCONFIG_VERSION='"2026-06-04"' \
      -c "deps/quickjs/$src.c" -o "$obj"
  fi
  objects+=("$obj")
done
"$cc" "${flags[@]}" -Wall -Werror -c src/runtime.c -o "$out/runtime.o"
objects+=("$out/runtime.o")
archive="$out/libphub_phaser.a"
if [[ $platform == android-arm64 ]]; then
  # Start with Rust's staticlib (already contains Skia), then add C objects.
  cp "$rust/libphub_phaser.a" "$archive"
  "$AR_aarch64_linux_android" rcs "$archive" "${objects[@]}"
else
  libtool -static -o "$archive" "${objects[@]}" "$rust/libphub_phaser.a" 2>"$out/libtool.log" || {
    cat "$out/libtool.log" >&2; exit 1;
  }
fi
if [[ $mode == test ]]; then
  node tests/host.js
  clang -Wall -Werror -Iinclude tests/{smoke,resources,limits}.c "$archive" -lc++ \
    -framework IOSurface -framework AppKit -framework CoreText -framework CoreGraphics \
    -framework CoreFoundation -framework CoreServices -framework Metal -framework QuartzCore \
    -framework OpenGL -o "$out/smoke"
  # Real paths under a separate fixture root exercise basename collisions.
  fixture="$(mktemp -d "$out/resources.XXXXXX")"
  trap 'rm -rf "$fixture"' EXIT
  mkdir -p "$fixture"/{a,b,assets}
  cp "$package/assets/star.png" "$fixture/a/p.png"
  cp "$package/assets/saucer.png" "$fixture/b/p.png"
  cp "$package/assets/chime.wav" "$fixture/assets/chime.wav"
  cp "$package/assets/chime.wav" "$fixture/b/ring.wav"
  python3 -c 'import subprocess,sys; subprocess.run(sys.argv[1:], check=True, timeout=90)' \
    "$out/smoke" "$package" "$fixture"
fi
