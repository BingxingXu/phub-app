#!/bin/bash
# Run against the built Mac engine without requiring a published game.
set -euo pipefail
cd "$(dirname "$0")/../.."
root="$PWD"
cd "${PHUB_PHASER_RUNTIME:-../native/phaser-runtime}"
cmp "$root/../native/phaser-runtime/js/host.js" out/engine/host.js
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT
xcrun clang++ -std=c++17 -Wall -Wextra -Werror -Iinclude "$root/native/tests/PhaserProgressSmoke.cpp" \
  out/macos-arm64/libphub_phaser.a -framework IOSurface -framework AppKit -framework CoreText \
  -framework CoreGraphics -framework CoreFoundation -framework CoreServices -framework Metal \
  -framework QuartzCore -framework OpenGL -o "$out/progress"
"$out/progress"
