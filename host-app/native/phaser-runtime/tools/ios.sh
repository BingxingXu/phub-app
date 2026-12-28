#!/usr/bin/env bash
# Build for a physical iPhone/iPad. Install the Rust target once with
# rustup target add aarch64-apple-ios
set -euo pipefail
cd "$(dirname "$0")/.."
out=out/ios-arm64
target=aarch64-apple-ios
rust="target/ios/$target/release"
mkdir -p "$out"

export IPHONEOS_DEPLOYMENT_TARGET="${IPHONEOS_DEPLOYMENT_TARGET:-15.0}"
sdk="$(xcrun --sdk iphoneos --show-sdk-path)"
cc="$(xcrun --sdk iphoneos --find clang)"
device=(-target "arm64-apple-ios$IPHONEOS_DEPLOYMENT_TARGET" -isysroot "$sdk")

python3 tools/prepare.py
cargo build --release --locked --target-dir target/ios --target "$target"
for license in "$rust"/build/skia-bindings-*/out/skia/LICENSE_SKIA; do
  if [[ -f "$license" ]]; then
    cp "$license" out/engine/LICENSE-Skia
    break
  fi
done

flags=("${device[@]}" -O2 -fPIC -fvisibility=hidden -fwrapv -fno-strict-aliasing -Ideps/quickjs -Iinclude)
objects=()
for src in quickjs libregexp libunicode dtoa cutils; do
  "$cc" "${flags[@]}" -D_GNU_SOURCE -DCONFIG_VERSION='"2026-06-04"' \
    -c "deps/quickjs/$src.c" -o "$out/$src.o"
  objects+=("$out/$src.o")
done
"$cc" "${flags[@]}" -fvisibility=default -Wall -Werror -c src/runtime.c -o "$out/runtime.o"
# PrimJS also defines several QuickJS internals. A static archive preserves
# private externs, so resolve and localize them inside one relocatable object
# before linking the two independent engines into the device executable.
xcrun --sdk iphoneos ld -r -arch arm64 -platform_version ios "$IPHONEOS_DEPLOYMENT_TARGET" \
  "$(xcrun --sdk iphoneos --show-sdk-version)" -o "$out/engine.o" "$out/runtime.o" "${objects[@]}"
xcrun nm -gUj "$out/engine.o" | LC_ALL=C sort > "$out/engine.exports"
printf '%s\n' _ph_close _ph_error _ph_interrupt _ph_open _ph_post _ph_step _ph_visible \
  | diff -u - "$out/engine.exports"

archive="$out/libphub_phaser.a"
xcrun --sdk iphoneos libtool -static -o "$archive" "$out/engine.o" \
  "$rust/libphub_phaser.a" 2>"$out/libtool.log" || {
  cat "$out/libtool.log" >&2
  exit 1
}

# An archive alone cannot expose missing framework references or SDK mixups.
# Link an unsigned device executable without running or installing anything.
"$cc" "${device[@]}" -Iinclude -x c - -x none "$archive" -lc++ -lobjc \
  -framework UIKit -framework Foundation -framework CoreFoundation \
  -framework CoreGraphics -framework CoreText -framework ImageIO \
  -framework MobileCoreServices -framework QuartzCore -framework Metal \
  -framework IOSurface -framework OpenGLES -o "$out/link-check" <<'C'
#include "phub_phaser.h"
int main(void) {
  PhGame *game = ph_open(&(PhConfig){PH_ABI_VERSION, 1, 1}, (PhHost){0}, NULL);
  ph_close(game);
  return 0;
}
C
echo "iOS arm64 device archive ready at $PWD/$archive"
